package io.floci.aws.services.s3;

import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.EventStreamMessages;
import io.floci.aws.testing.EventStreamMessages.Message;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarServiceSettingsProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * S3 Select through the real floci-duck sidecar with {@code s3.enforce-auth} on, where S3 verifies every signature:
 * the query reads the object with the caller's own key, which S3 accepts, rather than an account's id, which signs
 * nothing S3 would verify. An unsigned caller's query is refused, a public object included.
 */
@QuarkusTest
@TestProfile(SidecarServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class S3SelectDuckAuthEnforcedDockerNightlyIntegrationTest {

    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String JSON = "<JSON/>";
    private static final S3RequestSigner DEFAULT_ACCOUNT = S3RequestSigner.signedAs("test", "test");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    FlociDuckClient duck;

    @Inject
    IamService iam;

    private final String bucket = "select-signed-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void startTheSidecar() {
        // JSON goes to floci-duck only while it runs; a first query starts it.
        duck.query("SELECT 1 AS ok", null);
    }

    @Test
    void theDefaultAccountsQueryReadsWithItsKey() {
        createWithRows(DEFAULT_ACCOUNT, "{\"name\":\"default account\"}\n");

        assertEquals("{\"name\":\"default account\"}\n", select(DEFAULT_ACCOUNT, "SELECT s.name FROM S3Object s"));
    }

    @Test
    void anotherAccountsQueryReadsItsOwnBucketWithItsKey() {
        AccessKey key = SignedIamUsers.createUser(iam, cleanup, OTHER_ACCOUNT, "select-" + bucket, "s3",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\","
                        + "\"Resource\":\"*\"}]}");
        S3RequestSigner otherAccount = S3RequestSigner.signedAs(key.getAccessKeyId(), key.getSecretAccessKey());
        createWithRows(DEFAULT_ACCOUNT, "{\"name\":\"default account\"}\n");
        createWithRows(otherAccount, "{\"name\":\"other account\"}\n");

        assertEquals("{\"name\":\"other account\"}\n", select(otherAccount, "SELECT s.name FROM S3Object s"));
    }

    /**
     * An unsigned query is refused even on an object a bucket policy makes public, as botocore's SelectObjectContent
     * page says: "Amazon S3 Select does not support anonymous access."
     */
    @Test
    void anUnsignedQueryIsRefusedEvenOnAPublicObject() {
        createWithRows(DEFAULT_ACCOUNT, "{\"name\":\"public\"}\n");
        given().filter(DEFAULT_ACCOUNT).delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        given().filter(DEFAULT_ACCOUNT)
                .contentType("application/json")
                .body("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                        + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}")
                .put("/" + bucket + "?policy")
                .then()
                .statusCode(200);

        given()
                .queryParam("select", "")
                .queryParam("select-type", "2")
                .body(S3SelectRequests.body("SELECT s.name FROM S3Object s", JSON, JSON))
                .post("/" + bucket + "/rows.json")
                .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));
    }

    private void createWithRows(S3RequestSigner signer, String rows) {
        given().filter(signer).put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> given().filter(signer).delete("/" + bucket));
        given().filter(signer).body(rows).put("/" + bucket + "/rows.json").then().statusCode(200);
        cleanup.register(() -> given().filter(signer).delete("/" + bucket + "/rows.json"));
    }

    private String select(S3RequestSigner signer, String expression) {
        byte[] stream = given().filter(signer)
                .queryParam("select", "")
                .queryParam("select-type", "2")
                .body(S3SelectRequests.body(expression, JSON, JSON))
                .post("/" + bucket + "/rows.json")
                .then()
                .statusCode(200)
                .extract()
                .asByteArray();
        StringBuilder records = new StringBuilder();
        for (Message message : EventStreamMessages.decode(stream)) {
            if ("Records".equals(message.type())) {
                records.append(new String(message.payload(), StandardCharsets.UTF_8));
            }
        }
        return records.toString();
    }
}
