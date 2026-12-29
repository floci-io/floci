package io.floci.aws.services.secretsmanager;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A member of a Secrets Manager request that is sent as null is one left out. */
@QuarkusTest
class SecretsManagerNullMembersIntegrationTest {

    private static final String AUTH = auth("318273645505", "us-east-1", "secretsmanager");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void createSecret() {
        secret("CreateSecret", """
                {"Name": "nulls", "Description": "kept", "SecretString": "first"}""");
        cleanup.register(() -> secret("DeleteSecret", """
                {"SecretId": "nulls", "ForceDeleteWithoutRecovery": true}"""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SecretString", "SecretBinary", "Description", "KmsKeyId"})
    void anUpdateKeepsWhatItGivesAsNull(String member) {
        Map<String, Object> before = value("{\"SecretId\": \"nulls\"}");

        secret("UpdateSecret", "{\"SecretId\": \"nulls\", \"" + member + "\": null}");

        assertEquals(before, value("{\"SecretId\": \"nulls\"}"));
        secret("DescribeSecret", "{\"SecretId\": \"nulls\"}")
                .body("Description", equalTo("kept")).body("$", not(hasKey("KmsKeyId")));
    }

    @Test
    void aValueIsReadWithoutItsNulls() {
        String version = secret("PutSecretValue", """
                {"SecretId": "nulls", "SecretString": "second", "SecretBinary": null, "ClientRequestToken": null}""")
                .body("VersionId", not(equalTo("null"))).extract().path("VersionId");

        Map<String, Object> value = value("{\"SecretId\": \"nulls\", \"VersionId\": null, \"VersionStage\": null}");

        assertEquals(List.of(version, "second", false),
                List.of(value.get("VersionId"), value.get("SecretString"), value.containsKey("SecretBinary")));
    }

    @Test
    void aSecretCreatedWithNullsIsTheOneWithoutThem() {
        secret("CreateSecret", """
                {"Name": "defaults", "SecretString": "first", "SecretBinary": null, "Description": null,
                 "KmsKeyId": null}""");
        cleanup.register(() -> secret("DeleteSecret", """
                {"SecretId": "defaults", "ForceDeleteWithoutRecovery": true}"""));

        secret("DescribeSecret", "{\"SecretId\": \"defaults\"}")
                .body("$", not(hasKey("Description"))).body("$", not(hasKey("KmsKeyId")));
    }

    @Test
    void aNullIsNoValueForASecret() {
        send("PutSecretValue", "{\"SecretId\": \"nulls\", \"SecretString\": null}").statusCode(400)
                .body("__type", containsString("InvalidParameterException"));

        assertEquals("first", value("{\"SecretId\": \"nulls\"}").get("SecretString"));
    }

    private static Map<String, Object> value(String body) {
        return secret("GetSecretValue", body).extract().path("$");
    }

    private static ValidatableResponse secret(String action, String body) {
        return send(action, body).statusCode(200);
    }

    private static ValidatableResponse send(String action, String body) {
        return given().header("Authorization", AUTH).header("X-Amz-Target", "secretsmanager." + action)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then();
    }
}
