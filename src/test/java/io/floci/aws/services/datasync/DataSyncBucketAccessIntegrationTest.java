package io.floci.aws.services.datasync;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What the bucket access role of a location lets a task execution do. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DataSyncBucketAccessIntegrationTest {

    private static final String POLICY = "buckets";

    private DataSyncTransferFixture fixture;
    private IamClient iam;
    private String role;
    private String source;
    private String destination;

    @BeforeEach
    void setUp() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        fixture = new DataSyncTransferFixture();
        iam = AwsTestClients.create(IamClient.builder(), "000000000000", Region.AWS_GLOBAL);
        role = EnforcementFixtures.uniqueName("datasync-access");
        source = fixture.bucket();
        destination = fixture.bucket();
        fixture.put(source, "a.txt", "a");
        fixture.put(source, "b.txt", "bb");
    }

    @AfterEach
    void tearDown() {
        try (DataSyncTransferFixture buckets = fixture; IamClient roles = iam) {
            roles.listRolePolicies(request -> request.roleName(role)).policyNames()
                    .forEach(policy -> roles.deleteRolePolicy(request -> request.roleName(role).policyName(policy)));
            roles.deleteRole(request -> request.roleName(role));
        }
    }

    private void createRole(String service) {
        iam.createRole(request -> request.roleName(role)
                .assumeRolePolicyDocument(EnforcementFixtures.serviceTrust(service)));
    }

    private void allow(String... statements) {
        iam.putRolePolicy(request -> request.roleName(role).policyName(POLICY)
                .policyDocument(EnforcementFixtures.policyOf(String.join(",", statements))));
    }

    private JsonNode run() throws Exception {
        String roleArn = "arn:aws:iam::000000000000:role/" + role;
        return fixture.run(fixture.task(fixture.location(source, "/", "STANDARD", roleArn),
                fixture.location(destination, "/", "STANDARD", roleArn),
                ", \"Options\": {\"VerifyMode\": \"ONLY_FILES_TRANSFERRED\"}"));
    }

    private static void assertEndsWhilePreparing(JsonNode execution) {
        assertEquals("ERROR", execution.at("/Result/PrepareStatus").asString(), execution.toString());
        assertEquals("PENDING", execution.at("/Result/TransferStatus").asString());
        assertEquals("FsS3UnableToConnectToEndpoint", execution.at("/Result/ErrorCode").asString());
    }

    @Test
    void roleWithAccessCopies() throws Exception {
        createRole("datasync.amazonaws.com");
        allow(EnforcementFixtures.statement("Allow", "s3:*", "*"));

        JsonNode execution = run();

        assertEquals("SUCCESS", execution.path("Status").asString(), execution.toString());
        assertEquals(Map.of("a.txt", 1L, "b.txt", 2L), fixture.sizes(destination));
    }

    @Test
    void roleWithoutAccessEndsTheExecutionWhilePreparing() throws Exception {
        createRole("datasync.amazonaws.com");

        assertEndsWhilePreparing(run());
        assertEquals(Map.of(), fixture.sizes(destination));
    }

    @Test
    void roleThatDoesNotTrustDataSyncEndsTheExecutionWhilePreparing() throws Exception {
        createRole("ec2.amazonaws.com");
        allow(EnforcementFixtures.statement("Allow", "s3:*", "*"));

        assertEndsWhilePreparing(run());
    }

    @Test
    void objectTheRoleMayNotReadIsLeftOut() throws Exception {
        createRole("datasync.amazonaws.com");
        allow(EnforcementFixtures.statement("Allow", "s3:*", "*"), EnforcementFixtures.statement("Deny",
                List.of("s3:GetObject"), "arn:aws:s3:::" + source + "/a.txt"));

        JsonNode execution = run();

        assertEquals("ERROR", execution.at("/Result/TransferStatus").asString(), execution.toString());
        assertEquals(Map.of("b.txt", 2L), fixture.sizes(destination));
    }
}
