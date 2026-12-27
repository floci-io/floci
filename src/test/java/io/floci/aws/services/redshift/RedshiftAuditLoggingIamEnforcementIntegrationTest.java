package io.floci.aws.services.redshift;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * EnableLogging needs the bucket's policy to let Amazon Redshift read the bucket's ACL and put the logs, as the
 * management guide's bucket policy does, and a cluster in an opt-in Region needs it for the Region-specific service
 * principal: "Regions that aren't enabled by default, also known as "opt-in" Regions, require a Region-specific service
 * principal name".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftAuditLoggingIamEnforcementIntegrationTest {

    private static final String BOTH = "\"s3:PutObject\",\"s3:GetBucketAcl\"";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectMock
    RedshiftContainerManager containerManager;

    @InjectMock
    RedshiftProxyManager proxyManager;

    @BeforeEach
    void prepareRuntime() {
        when(containerManager.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("mock-container", "cluster", "localhost", 5432));
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1, redshift.amazonaws.com",
            "af-south-1, redshift.af-south-1.amazonaws.com"})
    void aBucketPolicyAllowingTheRegionsPrincipalBothActionsAdmitsTheLogs(String region, String principal) {
        String cluster = cluster(region);

        enableLogging(region, cluster, bucket(principal, BOTH))
                .statusCode(200)
                .body(containsString("<LoggingEnabled>true</LoggingEnabled>"));
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1, ses.amazonaws.com",
            "us-east-1, redshift.af-south-1.amazonaws.com",
            "af-south-1, redshift.amazonaws.com",
            "af-south-1, redshift.eu-south-1.amazonaws.com"})
    void aBucketPolicyAllowingAnotherPrincipalIsRefused(String region, String principal) {
        String cluster = cluster(region);

        assertRefused(enableLogging(region, cluster, bucket(principal, BOTH)));
    }

    @ParameterizedTest
    @CsvSource({"s3:PutObject", "s3:GetBucketAcl"})
    void aBucketPolicyAllowingOneOfTheActionsIsRefused(String action) {
        String cluster = cluster("us-east-1");

        assertRefused(enableLogging("us-east-1", cluster, bucket("redshift.amazonaws.com", "\"" + action + "\"")));
    }

    private static void assertRefused(ValidatableResponse response) {
        response.statusCode(400).body(containsString("<Code>InsufficientS3BucketPolicyFault</Code>"));
    }

    private String cluster(String region) {
        String cluster = "audit-" + suffix();
        redshift(region, "CreateCluster", cluster, "NodeType", "dc2.large", "MasterUsername", "admin",
                "MasterUserPassword", "Secret123").statusCode(200);
        cleanup.register(() -> redshift(region, "DeleteCluster", cluster, "SkipFinalClusterSnapshot", "true"));
        return cluster;
    }

    private static ValidatableResponse enableLogging(String region, String cluster, String bucket) {
        return redshift(region, "EnableLogging", cluster, "BucketName", bucket, "S3KeyPrefix", "logs");
    }

    private static ValidatableResponse redshift(String region, String action, String cluster, String... params) {
        RequestSpecification request = QueryRequests.request("test", region, "redshift", action, params);
        return request.formParam("ClusterIdentifier", cluster).when().post("/").then();
    }

    /** A bucket whose policy is the guide's, allowing {@code principal} the {@code actions} on it and its objects. */
    private String bucket(String principal, String actions) {
        String bucket = "audit-logs-" + suffix();
        s3().when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> s3().when().delete("/" + bucket));
        s3().body("""
                {"Version":"2012-10-17","Statement":[{"Sid":"Put bucket policy needed for audit logging",
                 "Effect":"Allow","Principal":{"Service":"%s"},"Action":[%s],
                 "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"]}]}""".formatted(principal, actions, bucket, bucket))
                .when().put("/" + bucket + "?policy").then().statusCode(200);
        return bucket;
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", auth("test", "us-east-1", "s3"));
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
