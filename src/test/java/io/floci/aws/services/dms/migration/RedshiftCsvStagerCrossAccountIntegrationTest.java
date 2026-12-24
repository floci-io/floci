package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A DMS task staging into a bucket another account owns writes and deletes only what the bucket's policy allows its
 * role. The global bucket namespace lets the task's account find the bucket.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftCsvStagerCrossAccountIntegrationTest {

    private static final S3RequestSigner OWNER = S3RequestSigner.signedAs("test", "test");
    private static final String TASK_ACCOUNT = "000000000973";
    private static final String REGION = "us-east-1";
    private static final String TASK_ARN = "arn:aws:dms:us-east-1:000000000973:task:STAGER";
    private static final SourceTable ORDERS = new SourceTable(new TableName("public", "orders"), false, 0,
            List.of(new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1)));

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    RedshiftCsvStager stager;

    @Inject
    IamService iam;

    @Test
    void stagesIntoAnotherAccountsBucketOnlyWhatItsPolicyAllows() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "dms-stage-" + suffix;
        String roleName = "dms-stage-" + suffix;
        String roleArn = "arn:aws:iam::" + TASK_ACCOUNT + ":role/" + roleName;
        createRole(roleName);
        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        RedshiftEndpointOptions options = options(bucket, roleArn);

        assertThrows(RuntimeException.class, () -> stage(options, "none"));
        given().filter(OWNER).when().get("/" + bucket + "/" + key("none")).then().statusCode(404);

        putPolicy(bucket, "Allow", "s3:*", roleArn);
        stage(options, "allowed");
        given().filter(OWNER).when().get("/" + bucket + "/" + key("allowed")).then().statusCode(200);

        putPolicy(bucket, "Deny", "s3:*", roleArn);
        assertThrows(RuntimeException.class, () -> stage(options, "denied"));
        given().filter(OWNER).when().get("/" + bucket + "/" + key("denied")).then().statusCode(404);
        stager.deleteStagedKeys(TASK_ACCOUNT, REGION, TASK_ARN, options, List.of(key("allowed")));
        given().filter(OWNER).when().get("/" + bucket + "/" + key("allowed")).then().statusCode(200);

        putPolicy(bucket, "Allow", "s3:*", roleArn);
        stager.deleteStagedKeys(TASK_ACCOUNT, REGION, TASK_ARN, options, List.of(key("allowed")));
        given().filter(OWNER).when().get("/" + bucket + "/" + key("allowed")).then().statusCode(404);
    }

    private void stage(RedshiftEndpointOptions options, String runId) throws Exception {
        stager.stage(TASK_ACCOUNT, REGION, TASK_ARN, runId, ORDERS, options, out -> {
            out.write("1\n".getBytes(StandardCharsets.UTF_8));
            return 1L;
        }, () -> false);
    }

    private static String key(String runId) {
        return "dms/" + runId + "/public/orders/LOAD00000001.csv";
    }

    private void createRole(String name) {
        RequestScopes.runAs(TASK_ACCOUNT, () -> {
            iam.createRole(name, "/", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                    "Principal":{"Service":"dms.amazonaws.com"},"Action":"sts:AssumeRole"}]}""", null, 3600, Map.of());
            iam.putRolePolicy(name, "access", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""");
        });
        cleanup.register(() -> RequestScopes.runAs(TASK_ACCOUNT, () -> {
            iam.deleteRolePolicy(name, "access");
            iam.deleteRole(name);
        }));
    }

    private void putPolicy(String bucket, String effect, String action, String roleArn) {
        given().filter(OWNER).body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":{"AWS":"%s"},"Action":"%s",\
                "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"]}]}"""
                .formatted(effect, roleArn, action, bucket, bucket))
                .when().put("/" + bucket + "?policy").then().statusCode(200);
    }

    private static RedshiftEndpointOptions options(String bucket, String roleArn) {
        ObjectNode endpoint = JacksonConfig.jsonMapper().createObjectNode();
        endpoint.put("ExtraConnectionAttributes", "compressCsvFiles=false");
        endpoint.putObject("RedshiftSettings").put("BucketName", bucket).put("ServiceAccessRoleArn", roleArn);
        return RedshiftEndpointOptions.from(endpoint);
    }
}
