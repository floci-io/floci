package io.floci.aws.services.transfer;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class TransferCreateUserIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/transfer-role";
    private static final String KEY_BODY = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQDreproKeyMaterial user@floci";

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
            .extract().jsonPath().getString("ServerId");
    }

    private void createUser(String serverId, String userName, String extra) {
        given()
            .header("X-Amz-Target", "TransferService.CreateUser")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\":\"%s\",\"UserName\":\"%s\",\"Role\":\"%s\"%s}"
                    .formatted(serverId, userName, ROLE, extra))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServerId", equalTo(serverId))
            .body("UserName", equalTo(userName));
    }

    @Test
    void createUserAttachesSshPublicKeyBody() {
        String serverId = createServer();
        createUser(serverId, "keyed", ",\"SshPublicKeyBody\":\"" + KEY_BODY + "\"");

        given()
            .header("X-Amz-Target", "TransferService.DescribeUser")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\":\"%s\",\"UserName\":\"keyed\"}".formatted(serverId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("User.SshPublicKeys", hasSize(1))
            .body("User.SshPublicKeys[0].SshPublicKeyBody", equalTo(KEY_BODY))
            .body("User.SshPublicKeys[0].SshPublicKeyId", startsWith("key-"));

        given()
            .header("X-Amz-Target", "TransferService.ListUsers")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\":\"%s\"}".formatted(serverId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Users[0].SshPublicKeyCount", equalTo(1));
    }

    @Test
    void createUserWithoutSshPublicKeyBodyHasNoKeys() {
        String serverId = createServer();
        createUser(serverId, "plain", "");

        given()
            .header("X-Amz-Target", "TransferService.DescribeUser")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\":\"%s\",\"UserName\":\"plain\"}".formatted(serverId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("User.SshPublicKeys", hasSize(0));
    }
}
