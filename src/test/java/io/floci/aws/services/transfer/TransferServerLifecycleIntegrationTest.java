package io.floci.aws.services.transfer;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * Server lifecycle conformance (#2802): AWS's DeleteServer has no state
 * precondition (terraform destroy deletes running servers directly, without
 * calling StopServer first), and a newly created server ends up ONLINE
 * (terraform's post-create waiter expects STARTING -> ONLINE, never OFFLINE).
 */
@QuarkusTest
class TransferServerLifecycleIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private String createServer() {
        return given()
            .header("X-Amz-Target", "TransferService.CreateServer")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServerId", startsWith("s-"))
            .extract().jsonPath().getString("ServerId");
    }

    @Test
    void createServerComesUpOnline() {
        String serverId = createServer();

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.ServerId", equalTo(serverId))
            .body("Server.State", equalTo("ONLINE"));
    }

    // terraform-provider-aws reads Domain back from DescribeServer into a
    // ForceNew attribute defaulting to S3; a missing field re-plans as a
    // replacement on every run.
    @Test
    void describeServerReportsDomain() {
        String defaulted = createServer();

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + defaulted + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.Domain", equalTo("S3"));

        String efs = given()
            .header("X-Amz-Target", "TransferService.CreateServer")
            .contentType(CONTENT_TYPE)
            .body("{\"Domain\": \"EFS\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ServerId");

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + efs + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.Domain", equalTo("EFS"));
    }

    @Test
    void describeAndUpdateServerPreserveDetailStructures() {
        String serverId = given()
            .header("X-Amz-Target", "TransferService.CreateServer")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "EndpointType": "VPC",
                    "EndpointDetails": {
                        "VpcId": "vpc-123",
                        "SubnetIds": ["subnet-a", "subnet-b"]
                    },
                    "IdentityProviderType": "API_GATEWAY",
                    "IdentityProviderDetails": {
                        "Url": "https://idp.example.com",
                        "InvocationRole": "arn:aws:iam::000000000000:role/transfer-idp"
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ServerId");

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.EndpointDetails.VpcId", equalTo("vpc-123"))
            .body("Server.EndpointDetails.SubnetIds", equalTo(List.of("subnet-a", "subnet-b")))
            .body("Server.IdentityProviderDetails.Url", equalTo("https://idp.example.com"))
            .body("Server.IdentityProviderDetails.InvocationRole",
                    equalTo("arn:aws:iam::000000000000:role/transfer-idp"));

        given()
            .header("X-Amz-Target", "TransferService.UpdateServer")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ServerId": "%s",
                    "EndpointDetails": {
                        "VpcId": "vpc-456",
                        "SecurityGroupIds": ["sg-a", "sg-b"]
                    },
                    "IdentityProviderDetails": {"Url": "https://other.example.com"}
                }
                """.formatted(serverId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServerId", equalTo(serverId));

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.EndpointDetails.VpcId", equalTo("vpc-456"))
            .body("Server.EndpointDetails.SecurityGroupIds", nullValue())
            .body("Server.IdentityProviderDetails.Url", equalTo("https://other.example.com"));

        given()
            .header("X-Amz-Target", "TransferService.UpdateServer")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ServerId": "%s", "IdentityProviderDetails": {}}
                """.formatted(serverId))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.EndpointDetails.VpcId", equalTo("vpc-456"))
            .body("Server.EndpointDetails.SecurityGroupIds", nullValue())
            .body("Server.IdentityProviderDetails", anEmptyMap());
    }

    @Test
    void deleteServerWhileOnline() {
        String serverId = createServer();

        // Never stopped, so still ONLINE - deletion must succeed anyway.
        given()
            .header("X-Amz-Target", "TransferService.DeleteServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void deleteServerWhileOffline() {
        String serverId = createServer();

        given()
            .header("X-Amz-Target", "TransferService.StopServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "TransferService.DeleteServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void deleteServerCascadesToUsers() {
        String serverId = createServer();

        given()
            .header("X-Amz-Target", "TransferService.CreateUser")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ServerId": "%s",
                    "UserName": "alice",
                    "Role": "arn:aws:iam::000000000000:role/transfer-role"
                }
                """.formatted(serverId))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Users no longer block deletion of a running server.
        given()
            .header("X-Amz-Target", "TransferService.DeleteServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    // CreateUser's SshPublicKeyBody must be stored with the new user, as on
    // AWS; it used to be accepted with a 200 and then dropped (#11966).
    @Test
    void createUserAttachesTheSshPublicKeyItWasGiven() {
        String serverId = createServer();
        String keyBody = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQDreproKeyMaterial repro@floci";

        given()
            .header("X-Amz-Target", "TransferService.CreateUser")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ServerId": "%s",
                    "UserName": "keyuser",
                    "Role": "arn:aws:iam::000000000000:role/transfer-role",
                    "SshPublicKeyBody": "%s"
                }
                """.formatted(serverId, keyBody))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServerId", equalTo(serverId))
            .body("UserName", equalTo("keyuser"));

        given()
            .header("X-Amz-Target", "TransferService.DescribeUser")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\", \"UserName\": \"keyuser\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("User.SshPublicKeys", hasSize(1))
            .body("User.SshPublicKeys[0].SshPublicKeyBody", equalTo(keyBody))
            .body("User.SshPublicKeys[0].SshPublicKeyId", startsWith("key-"));

        given()
            .header("X-Amz-Target", "TransferService.ListUsers")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Users[0].SshPublicKeyCount", equalTo(1));

        // A user created without a key still has none.
        given()
            .header("X-Amz-Target", "TransferService.CreateUser")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ServerId": "%s",
                    "UserName": "nokeyuser",
                    "Role": "arn:aws:iam::000000000000:role/transfer-role"
                }
                """.formatted(serverId))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "TransferService.DescribeUser")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"" + serverId + "\", \"UserName\": \"nokeyuser\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("User.SshPublicKeys", hasSize(0));
    }

    @Test
    void deleteMissingServerReturnsNotFound() {
        given()
            .header("X-Amz-Target", "TransferService.DeleteServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\": \"s-00000000000000000\"}")
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }
}
