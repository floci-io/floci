package io.floci.aws.services.efs;

import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EfsIntegrationTest {

    private String fileSystemId;
    private String mountTargetId;
    private String accessPointId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createFileSystem() {
        fileSystemId = given()
            .contentType("application/json")
            .body("""
                {
                    "CreationToken": "my-token",
                    "PerformanceMode": "generalPurpose",
                    "Encrypted": true,
                    "Tags": [{"Key": "Name", "Value": "MyFS"}]
                }
                """)
        .when()
            .post("/2015-02-01/file-systems")
        .then()
            .statusCode(201)
            .body("FileSystemId", startsWith("fs-"))
            .body("Encrypted", equalTo(true))
            .body("NumberOfMountTargets", equalTo(0))
            .body("FileSystemProtection.ReplicationOverwriteProtection", equalTo("ENABLED"))
            .body("Tags[0].Value", equalTo("MyFS"))
            .extract().jsonPath().getString("FileSystemId");
    }

    @Test
    @Order(2)
    void describeFileSystemsByFileSystemId() {
    given()
        .queryParam("FileSystemId", fileSystemId)
    .when()
        .get("/2015-02-01/file-systems")
    .then()
        .statusCode(200)
        .body("FileSystems.size()", equalTo(1))
        .body("FileSystems[0].FileSystemId", equalTo(fileSystemId));
    }

    @Test
    @Order(3)
    void updateFileSystem() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ThroughputMode": "provisioned",
                    "ProvisionedThroughputInMibps": 50.0
                }
                """)
        .when()
            .put("/2015-02-01/file-systems/" + fileSystemId)
        .then()
            .statusCode(202)
            .body("ProvisionedThroughputInMibps", equalTo(50.0f));
    }

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    /** A VPC and a subnet in {@code availabilityZone} made through the EC2 API: a mount target reads its placement there. */
    private record Network(String vpcId, String subnetId) {}

    private static Network networkIn(String availabilityZone, String thirdOctet) {
        String vpcId = Ec2Requests.createVpc(ACCOUNT, "10." + thirdOctet + ".0.0/24");
        String subnetId = Ec2Requests.ec2("CreateSubnet", ACCOUNT, REGION)
                .formParam("VpcId", vpcId)
                .formParam("CidrBlock", "10." + thirdOctet + ".0.0/25")
                .formParam("AvailabilityZone", availabilityZone)
                .post("/").then().statusCode(200).extract().path("CreateSubnetResponse.subnet.subnetId");
        return new Network(vpcId, subnetId);
    }

    @Test
    @Order(4)
    void createMountTarget() {
        Network network = networkIn("us-east-1b", "41");
        mountTargetId = given()
            .contentType("application/json")
            .body("""
                {
                    "FileSystemId": "%s",
                    "SubnetId": "%s",
                    "SecurityGroups": ["sg-11111"]
                }
                """.formatted(fileSystemId, network.subnetId()))
        .when()
            .post("/2015-02-01/mount-targets")
        .then()
            .statusCode(200)
            .body("MountTargetId", startsWith("fsmt-"))
            .body("FileSystemId", equalTo(fileSystemId))
            .body("SubnetId", equalTo(network.subnetId()))
            .body("VpcId", equalTo(network.vpcId()))
            .body("AvailabilityZoneName", equalTo("us-east-1b"))
            // The zone id EC2 reports for the same zone, so a mount target agrees with its subnet.
            .body("AvailabilityZoneId", equalTo("use1-az2"))
            .extract().jsonPath().getString("MountTargetId");
    }

    @Test
    @Order(5)
    void describeMountTargets() {
        given()
            .contentType("application/json")
            .queryParam("FileSystemId", fileSystemId)
        .when()
            .get("/2015-02-01/mount-targets")
        .then()
            .statusCode(200)
            .body("MountTargets.MountTargetId", hasItem(mountTargetId));
    }
    
    @Test
    @Order(6)
    void modifyMountTargetSecurityGroups() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "SecurityGroups": ["sg-22222"]
                }
                """)
        .when()
            .put("/2015-02-01/mount-targets/" + mountTargetId + "/security-groups")
        .then()
            .statusCode(204);
            
        given()
            .contentType("application/json")
        .when()
            .get("/2015-02-01/mount-targets/" + mountTargetId + "/security-groups")
        .then()
            .statusCode(200)
            .body("SecurityGroups", hasItem("sg-22222"));
    }

    @Test
    @Order(7)
    void createAccessPoint() {
        accessPointId = given()
            .contentType("application/json")
            .body("""
                {
                    "ClientToken": "ap-token",
                    "FileSystemId": "%s"
                }
                """.formatted(fileSystemId))
        .when()
            .post("/2015-02-01/access-points")
        .then()
            .statusCode(200)
            .body("AccessPointId", startsWith("fsap-"))
            .body("FileSystemId", equalTo(fileSystemId))
            .extract().jsonPath().getString("AccessPointId");
    }

    @Test
    @Order(8)
    void describeAccessPoints() {
        given()
            .contentType("application/json")
            .queryParam("FileSystemId", fileSystemId)
        .when()
            .get("/2015-02-01/access-points")
        .then()
            .statusCode(200)
            .body("AccessPoints.AccessPointId", hasItem(accessPointId));
    }
    
    @Test
    @Order(9)
    void manageFileSystemPolicy() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "Policy": "{\\"Statement\\": []}"
                }
                """)
        .when()
            .put("/2015-02-01/file-systems/" + fileSystemId + "/policy")
        .then()
            .statusCode(200)
            .body("Policy", equalTo("{\"Statement\": []}"));
            
        given()
            .contentType("application/json")
        .when()
            .get("/2015-02-01/file-systems/" + fileSystemId + "/policy")
        .then()
            .statusCode(200)
            .body("Policy", equalTo("{\"Statement\": []}"));
    }

    @Test
    @Order(10)
    void describeReportsProtectionEnabledByDefault() {
        given()
            .queryParam("FileSystemId", fileSystemId)
        .when()
            .get("/2015-02-01/file-systems")
        .then()
            .statusCode(200)
            .body("FileSystems[0].FileSystemProtection.ReplicationOverwriteProtection",
                    equalTo("ENABLED"));
    }

    @Test
    @Order(11)
    void updateFileSystemProtection() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ReplicationOverwriteProtection": "DISABLED"
                }
                """)
        .when()
            .put("/2015-02-01/file-systems/" + fileSystemId + "/protection")
        .then()
            .statusCode(200)
            .body("ReplicationOverwriteProtection", equalTo("DISABLED"));

        // The change has to survive the round trip, not just echo back: the terraform
        // provider reads protection back through DescribeFileSystems.
        given()
            .queryParam("FileSystemId", fileSystemId)
        .when()
            .get("/2015-02-01/file-systems")
        .then()
            .statusCode(200)
            .body("FileSystems[0].FileSystemProtection.ReplicationOverwriteProtection",
                    equalTo("DISABLED"));
    }

    @Test
    @Order(12)
    void updateFileSystemProtectionOnMissingFileSystemIs404() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "ReplicationOverwriteProtection": "DISABLED"
                }
                """)
        .when()
            .put("/2015-02-01/file-systems/fs-does-not-exist/protection")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(13)
    void deleteResources() {
        given()
            .contentType("application/json")
        .when()
            .delete("/2015-02-01/access-points/" + accessPointId)
        .then()
            .statusCode(204);

        given()
            .contentType("application/json")
        .when()
            .delete("/2015-02-01/mount-targets/" + mountTargetId)
        .then()
            .statusCode(204);

        given()
            .contentType("application/json")
        .when()
            .delete("/2015-02-01/file-systems/" + fileSystemId)
        .then()
            .statusCode(204);
            
        given()
            .contentType("application/json")
        .when()
            .get("/2015-02-01/file-systems")
        .then()
            .statusCode(200)
            .body("FileSystems.FileSystemId", not(hasItem(fileSystemId)));
    }

    @Test
    @Order(14)
    void createMountTargetKeepsItsAddressTypeAndAddressesPerType() {
        String ipv6FileSystemId = given()
            .contentType("application/json")
            .body("{\"CreationToken\": \"mount-target-address-types\"}")
        .when()
            .post("/2015-02-01/file-systems")
        .then()
            .statusCode(201)
            .extract().jsonPath().getString("FileSystemId");

        given()
            .contentType("application/json")
            .body("""
                {"FileSystemId": "%s", "SubnetId": "%s",
                 "IpAddressType": "IPV6_ONLY", "Ipv6Address": "2600:1f18::1"}
                """.formatted(ipv6FileSystemId, networkIn("us-east-1a", "42").subnetId()))
        .when()
            .post("/2015-02-01/mount-targets")
        .then()
            .statusCode(200)
            .body("IpAddressType", equalTo("IPV6_ONLY"))
            .body("Ipv6Address", equalTo("2600:1f18::1"))
            .body("IpAddress", nullValue());

        given()
            .queryParam("FileSystemId", ipv6FileSystemId)
        .when()
            .get("/2015-02-01/mount-targets")
        .then()
            .statusCode(200)
            .body("MountTargets[0].IpAddressType", equalTo("IPV6_ONLY"))
            .body("MountTargets[0].Ipv6Address", equalTo("2600:1f18::1"))
            .body("MountTargets[0].IpAddress", nullValue());
    }

    @Test
    @Order(16)
    void createMountTargetAssignsAnIpv6AddressWhenTheTypeNeedsOneAndNoneIsGiven() {
        String dualFileSystemId = given()
            .contentType("application/json")
            .body("{\"CreationToken\": \"mount-target-dual-stack\"}")
        .when()
            .post("/2015-02-01/file-systems")
        .then()
            .statusCode(201)
            .extract().jsonPath().getString("FileSystemId");

        given()
            .contentType("application/json")
            .body("""
                {"FileSystemId": "%s", "SubnetId": "%s", "IpAddressType": "DUAL_STACK"}
                """.formatted(dualFileSystemId, networkIn("us-east-1a", "43").subnetId()))
        .when()
            .post("/2015-02-01/mount-targets")
        .then()
            .statusCode(200)
            .body("IpAddress", equalTo("10.0.0.10"))
            .body("Ipv6Address", equalTo("2001:db8::10"));
    }

    @Test
    @Order(17)
    void createMountTargetRejectsAnAddressThatContradictsItsAddressType() {
        String fileSystemWithBadRequests = given()
            .contentType("application/json")
            .body("{\"CreationToken\": \"mount-target-contradiction\"}")
        .when()
            .post("/2015-02-01/file-systems")
        .then()
            .statusCode(201)
            .extract().jsonPath().getString("FileSystemId");

        String subnetId = networkIn("us-east-1a", "44").subnetId();
        for (String contradiction : new String[] {
                "\"IpAddressType\": \"IPV4_ONLY\", \"Ipv6Address\": \"2600:1f18::1\"",
                "\"IpAddressType\": \"IPV6_ONLY\", \"IpAddress\": \"10.0.5.5\""}) {
            given()
                .contentType("application/json")
                .body("{\"FileSystemId\": \"" + fileSystemWithBadRequests
                        + "\", \"SubnetId\": \"" + subnetId + "\", " + contradiction + "}")
            .when()
                .post("/2015-02-01/mount-targets")
            .then()
                .statusCode(400)
                .body(containsString("cannot be specified when IpAddressType"));
        }

        given()
            .queryParam("FileSystemId", fileSystemWithBadRequests)
        .when()
            .get("/2015-02-01/mount-targets")
        .then()
            .statusCode(200)
            .body("MountTargets", empty());
    }

    @Test
    @Order(15)
    void createMountTargetWithoutASubnetIsRejectedAndStoresNothing() {
        String bareFileSystemId = given()
            .contentType("application/json")
            .body("{\"CreationToken\": \"mount-target-no-subnet\"}")
        .when()
            .post("/2015-02-01/file-systems")
        .then()
            .statusCode(201)
            .extract().jsonPath().getString("FileSystemId");

        given()
            .contentType("application/json")
            .body("{\"FileSystemId\": \"" + bareFileSystemId + "\"}")
        .when()
            .post("/2015-02-01/mount-targets")
        .then()
            .statusCode(400);

        given()
            .queryParam("FileSystemId", bareFileSystemId)
        .when()
            .get("/2015-02-01/mount-targets")
        .then()
            .statusCode(200)
            .body("MountTargets", empty());
    }

    @Test
    @Order(40)
    void createMountTargetInASubnetEc2DoesNotHoldIsRefused() {
        String unknownSubnetFileSystemId = given()
            .contentType("application/json")
            .body("{\"CreationToken\": \"mount-target-unknown-subnet\"}")
        .when()
            .post("/2015-02-01/file-systems")
        .then()
            .statusCode(201)
            .extract().jsonPath().getString("FileSystemId");

        given()
            .contentType("application/json")
            .body("{\"FileSystemId\": \"%s\", \"SubnetId\": \"subnet-0123456789abcdef0\"}"
                    .formatted(unknownSubnetFileSystemId))
        .when()
            .post("/2015-02-01/mount-targets")
        .then()
            .statusCode(400)
            .body(containsString("SubnetNotFound"));

        given()
        .when()
            .get("/2015-02-01/mount-targets?FileSystemId=" + unknownSubnetFileSystemId)
        .then()
            .statusCode(200)
            .body("MountTargets", hasSize(0));
    }

    @Test
    @Order(41)
    void describeFileSystemsWithAnUnusedCreationTokenReturnsNone() {
        given()
            .queryParam("CreationToken", "no-file-system-has-this-token")
        .when()
            .get("/2015-02-01/file-systems")
        .then()
            .statusCode(200)
            .body("FileSystems", hasSize(0));
    }

    @Test
    @Order(42)
    void aFileSystemIsReplicatedToAnExistingOneAndTheConfigurationEnds() {
        String source = newFileSystem("replication-source-" + UUID.randomUUID());
        String target = newFileSystem("replication-target-" + UUID.randomUUID());
        given().contentType("application/json").body("{\"ReplicationOverwriteProtection\": \"DISABLED\"}")
        .when().put("/2015-02-01/file-systems/" + target + "/protection")
        .then().statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"Destinations\": [{\"FileSystemId\": \"" + target + "\"}]}")
        .when()
            .post("/2015-02-01/file-systems/" + source + "/replication-configuration")
        .then()
            .statusCode(200)
            .body("SourceFileSystemId", equalTo(source))
            .body("Destinations.size()", equalTo(1))
            .body("Destinations[0].FileSystemId", equalTo(target))
            .body("Destinations[0].Status", equalTo("ENABLED"));

        given().queryParam("FileSystemId", target)
        .when().get("/2015-02-01/file-systems/replication-configurations")
        .then().statusCode(200)
            .body("Replications.size()", equalTo(1))
            .body("Replications[0].SourceFileSystemId", equalTo(source));
        given().queryParam("FileSystemId", target)
        .when().get("/2015-02-01/file-systems")
        .then().statusCode(200)
            .body("FileSystems[0].FileSystemProtection.ReplicationOverwriteProtection", equalTo("REPLICATING"));

        given().when().delete("/2015-02-01/file-systems/" + source + "/replication-configuration")
        .then().statusCode(204);

        given().queryParam("FileSystemId", target)
        .when().get("/2015-02-01/file-systems/replication-configurations")
        .then().statusCode(404);
        given().queryParam("FileSystemId", target)
        .when().get("/2015-02-01/file-systems")
        .then().statusCode(200)
            .body("FileSystems[0].FileSystemProtection.ReplicationOverwriteProtection", equalTo("ENABLED"));
    }

    @Test
    @Order(43)
    void aDestinationWithItsProtectionOnIsRefused() {
        String source = newFileSystem("replication-source-2-" + UUID.randomUUID());
        String target = newFileSystem("replication-target-2-" + UUID.randomUUID());

        given()
            .contentType("application/json")
            .body("{\"Destinations\": [{\"FileSystemId\": \"" + target + "\"}]}")
        .when()
            .post("/2015-02-01/file-systems/" + source + "/replication-configuration")
        .then()
            .statusCode(400);
    }

    @Test
    @Order(44)
    void aFileSystemArnNamesTheSourceOfAReplicationConfigurationAndAnArnFromElsewhereIsNotFound() {
        String source = newFileSystem("replication-arn-source-" + UUID.randomUUID());
        String target = newFileSystem("replication-arn-target-" + UUID.randomUUID());
        given().contentType("application/json").body("{\"ReplicationOverwriteProtection\": \"DISABLED\"}")
        .when().put("/2015-02-01/file-systems/" + target + "/protection")
        .then().statusCode(200);
        String sourceArn = given().queryParam("FileSystemId", source)
                .when().get("/2015-02-01/file-systems")
                .then().statusCode(200).extract().path("FileSystems[0].FileSystemArn");
        String foreignArn = sourceArn.replaceFirst(":\\d{12}:", ":999999999999:");

        given()
            .contentType("application/json")
            .body("{\"Destinations\": [{\"FileSystemId\": \"" + target + "\"}]}")
            .pathParam("source", foreignArn)
        .when()
            .post("/2015-02-01/file-systems/{source}/replication-configuration")
        .then()
            .statusCode(404)
            .body(containsString("FileSystemNotFound"));

        given()
            .contentType("application/json")
            .body("{\"Destinations\": [{\"FileSystemId\": \"" + target + "\"}]}")
            .pathParam("source", sourceArn)
        .when()
            .post("/2015-02-01/file-systems/{source}/replication-configuration")
        .then()
            .statusCode(200)
            .body("SourceFileSystemId", equalTo(source));

        given().queryParam("FileSystemId", foreignArn)
        .when().get("/2015-02-01/file-systems/replication-configurations")
        .then().statusCode(404).body(containsString("FileSystemNotFound"));
        given().queryParam("FileSystemId", sourceArn)
        .when().get("/2015-02-01/file-systems/replication-configurations")
        .then().statusCode(200).body("Replications[0].SourceFileSystemId", equalTo(source));

        given().pathParam("source", sourceArn)
        .when().delete("/2015-02-01/file-systems/{source}/replication-configuration")
        .then().statusCode(204);
    }

    @Test
    @Order(100)
    void createMountSession() {
        String id = newFileSystem("mount-session");
        String arn = "arn:aws:elasticfilesystem:" + REGION + ":" + ACCOUNT + ":file-system/" + id;
        for (String name : new String[] {id, arn}) {
            given()
                .contentType("application/json")
                .body("{\"PreferredAvailabilityZoneId\": \"use1-az2\", \"NetworkOrigin\": \"AWS_NETWORK\"}")
                .pathParam("id", name)
            .when()
                .post("/2015-02-01/file-systems/{id}/mount-sessions")
            .then()
                .statusCode(200)
                .body("FileSystemId", equalTo(id))
                .body("PreferredAvailabilityZoneId", equalTo("use1-az2"))
                .body("Endpoints", hasSize(1))
                .body("Endpoints[0].AvailabilityZoneId", equalTo("use1-az2"))
                .body("Endpoints[0].Ipv4Address", notNullValue())
                .body("Endpoints[0].Port", equalTo(443))
                .body("Endpoints[0].MountToken", not(emptyOrNullString()))
                .body("Endpoints[0].IssuedAt", greaterThan(0));
        }
    }

    @Test
    @Order(101)
    void accountPreferencesAreLongIds() {
        given().when().get("/2015-02-01/account-preferences")
        .then()
            .statusCode(200)
            .body("ResourceIdPreference.ResourceIdType", equalTo("LONG_ID"))
            .body("ResourceIdPreference.Resources", contains("FILE_SYSTEM", "MOUNT_TARGET"))
            .body("$", not(hasKey("NextToken")));
        given().queryParam("MaxResults", 0).when().get("/2015-02-01/account-preferences")
        .then().statusCode(400);

        given().contentType("application/json").body("{\"ResourceIdType\": \"LONG_ID\"}")
        .when().put("/2015-02-01/account-preferences")
        .then().statusCode(200).body("ResourceIdPreference.ResourceIdType", equalTo("LONG_ID"));
        for (String body : new String[] {"{\"ResourceIdType\": \"SHORT_ID\"}", "{}"}) {
            given().contentType("application/json").body(body)
            .when().put("/2015-02-01/account-preferences")
            .then().statusCode(400).body(containsString("BadRequest"));
        }
    }

    private static String newFileSystem(String token) {
        return given()
            .contentType("application/json")
            .body("{\"CreationToken\": \"" + token + "\"}")
        .when()
            .post("/2015-02-01/file-systems")
        .then()
            .statusCode(201)
            .extract().jsonPath().getString("FileSystemId");
    }
}
