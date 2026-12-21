package io.floci.aws.services.rolesanywhere;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class RolesAnywhereIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String TEST_CERTIFICATE_PEM_JSON = String.join("\\n",
            "-----BEGIN CERTIFICATE-----",
            "MIIC9DCCAdygAwIBAgIUfzabzD8tJ09yniczWJ44kUZYWkAwDQYJKoZIhvcNAQEL",
            "BQAwGTEXMBUGA1UEAwwOZmxvY2ktZG1zLXRlc3QwIBcNMjYxMjA0MDk1MjQ4WhgP",
            "MjEyNjExMTAwOTUyNDhaMBkxFzAVBgNVBAMMDmZsb2NpLWRtcy10ZXN0MIIBIjAN",
            "BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwEHVZstYNZkxX7NTJlTVtN2nW+zH",
            "JVBBatmvj1zTABrltJze1Ue1qSkWQt1Tr2+YAxM74cGj4x+f8DVjCjv1apWylaZw",
            "rVrTSly7SNC0LUXcj1GBmyblNHlQADrgMN8gG0hvjcr3cTlBgofNVAcMjWozCr0B",
            "DCH5mS0lYK+Ue8F96xgkhuIIMD23G/eK9iFi6Iglq9y7kmLx/51Qq8dX0v7KmSWe",
            "fUjfvZYUfTe+1wheE0w7DqxOx7NxmtwbpdMV8MauHD8mJpOBTIb/Se684POwm2n+",
            "bKUe0fFtolePb84p5E5ygFokpavBJvFYZkNGwST9GQjBmTHuhh1jXG2pUQIDAQAB",
            "ozIwMDAdBgNVHQ4EFgQUxsp1n5i+NT4QZYrTjvM/i97p+qswDwYDVR0TAQH/BAUw",
            "AwEB/zANBgkqhkiG9w0BAQsFAAOCAQEAG9zQOyfzKTQe8JhySyrVleUdtiIcwwfL",
            "92DVu0HPciz5stlULtPuc40Y2kpIwWjCkFA+gP26W/h9tEYL0nMoKEYoD8Rnxuw+",
            "8GXZrMI2cGYTXuberP5vTnRmcUUuyjVx4Ewd0FhZKFl9tlkdDUWAfyG0nN1b8yGC",
            "TDohLdOgEQBkpvwwhi/liTJZgGd2IDums1E2wkgvOnYWxAZwVzECFbLJPrRvhCfu",
            "eJEDR/wl9qt+TI8+F3R+6WOqdlG1gy8gEtxH/q2Gpii/6oM1sig8Q/XUlKIdEQ9T",
            "WjMC6tpZFTPj5/7onCJQx/lu6aM5rGd8w+5yDDXlRJok3kXIHzBLMw==",
            "-----END CERTIFICATE-----") + "\\n";

    @Test
    void fullControlPlaneLifecycle() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String anchorBody = """
                {
                  "name": "anchor-%s",
                  "source": {
                    "sourceType": "CERTIFICATE_BUNDLE",
                    "sourceData": {
                      "x509CertificateData": "%s"
                    }
                  },
                  "tags": [{"key": "env", "value": "test"}]
                }
                """.formatted(suffix, TEST_CERTIFICATE_PEM_JSON);

        String anchorId = given()
                .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                .contentType("application/json")
                .body(anchorBody)
                .when().post("/trustanchors")
                .then().statusCode(201)
                .body("trustAnchor.trustAnchorId", notNullValue())
                .body("trustAnchor.enabled", equalTo(false))
                .body("trustAnchor.notificationSettings", hasSize(2))
                .extract().path("trustAnchor.trustAnchorId");

        String profileId = null;
        String crlId = null;
        try {
            String anchorArn = given()
                    .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().get("/trustanchor/" + anchorId)
                    .then().statusCode(200)
                    .body("trustAnchor.name", equalTo("anchor-" + suffix))
                    .extract().path("trustAnchor.trustAnchorArn");

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().post("/trustanchor/" + anchorId + "/enable")
                    .then().statusCode(200)
                    .body("trustAnchor.enabled", equalTo(true));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().post("/trustanchor/" + anchorId + "/disable")
                    .then().statusCode(200)
                    .body("trustAnchor.enabled", equalTo(false));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"name\":\"anchor-upd-" + suffix + "\"}")
                    .when().patch("/trustanchor/" + anchorId)
                    .then().statusCode(200)
                    .body("trustAnchor.name", equalTo("anchor-upd-" + suffix));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"trustAnchorId\":\"" + anchorId
                            + "\",\"notificationSettings\":[{\"enabled\":true,\"event\":\"CA_CERTIFICATE_EXPIRY\",\"threshold\":10}]}")
                    .when().patch("/put-notifications-settings")
                    .then().statusCode(200);

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"trustAnchorId\":\"" + anchorId
                            + "\",\"notificationSettingKeys\":[{\"event\":\"CA_CERTIFICATE_EXPIRY\"}]}")
                    .when().patch("/reset-notifications-settings")
                    .then().statusCode(200);

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .queryParam("resourceArn", anchorArn)
                    .when().get("/ListTagsForResource")
                    .then().statusCode(200)
                    .body("tags", hasSize(1));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"resourceArn\":\"" + anchorArn + "\",\"tags\":[{\"key\":\"team\",\"value\":\"platform\"}]}")
                    .when().post("/TagResource")
                    .then().statusCode(201);

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"resourceArn\":\"" + anchorArn + "\",\"tagKeys\":[\"env\"]}")
                    .when().post("/UntagResource")
                    .then().statusCode(200);

            profileId = given()
                    .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"name\":\"profile-" + suffix
                            + "\",\"roleArns\":[\"arn:aws:iam::" + ACCOUNT + ":role/TestRole\"],\"durationSeconds\":1800}")
                    .when().post("/profiles")
                    .then().statusCode(201)
                    .body("profile.durationSeconds", equalTo(1800))
                    .extract().path("profile.profileId");

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"certificateField\":\"x509Subject\",\"mappingRules\":[{\"specifier\":\"CN\"}]}")
                    .when().put("/profiles/" + profileId + "/mappings")
                    .then().statusCode(200)
                    .body("profile.attributeMappings", hasSize(1));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .queryParam("certificateField", "x509Subject")
                    .when().delete("/profiles/" + profileId + "/mappings")
                    .then().statusCode(200)
                    .body("profile.attributeMappings", hasSize(0));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().post("/profile/" + profileId + "/enable")
                    .then().statusCode(200)
                    .body("profile.enabled", equalTo(true));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().post("/profile/" + profileId + "/disable")
                    .then().statusCode(200)
                    .body("profile.enabled", equalTo(false));

            String crlData = Base64.getEncoder().encodeToString("dummy-crl".getBytes(StandardCharsets.UTF_8));
            crlId = given()
                    .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .contentType("application/json")
                    .body("{\"name\":\"crl-" + suffix + "\",\"crlData\":\"" + crlData
                            + "\",\"trustAnchorArn\":\"" + anchorArn + "\"}")
                    .when().post("/crls")
                    .then().statusCode(201)
                    .extract().path("crl.crlId");

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().post("/crl/" + crlId + "/enable")
                    .then().statusCode(200)
                    .body("crl.enabled", equalTo(true));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().post("/crl/" + crlId + "/disable")
                    .then().statusCode(200)
                    .body("crl.enabled", equalTo(false));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().get("/subjects")
                    .then().statusCode(200)
                    .body("subjects", hasSize(0));

            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().get("/subject/00000000-0000-0000-0000-000000000000")
                    .then().statusCode(404);
        } finally {
            if (crlId != null) {
                given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                        .when().delete("/crl/" + crlId);
            }
            if (profileId != null) {
                given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                        .when().delete("/profile/" + profileId);
            }
            given().header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                    .when().delete("/trustanchor/" + anchorId);
        }
    }
}
