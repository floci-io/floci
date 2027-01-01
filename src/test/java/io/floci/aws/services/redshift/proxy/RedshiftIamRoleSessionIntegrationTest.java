package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.CLUSTER_ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * COPY and UNLOAD with {@code IAM_ROLE 'SESSION'} reach Amazon S3 as the IAM identity the connection signed in as,
 * with no role attached to the cluster.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftIamRoleSessionIntegrationTest {

    private static final String USER_ACCOUNT = "000000000981";
    private static final String BUCKET_ACCOUNT = "000000000982";
    private static final String FORWARDED_ONLY = """
            {"Bool":{"aws:ViaAWSService":"true"},
            "ForAnyValue:StringEquals":{"aws:CalledVia":"redshift.amazonaws.com"}}""";
    private static final String DIRECT_ONLY = "{\"Bool\":{\"aws:ViaAWSService\":\"false\"}}";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    private RedshiftRoleChainFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new RedshiftRoleChainFixture(endpoint.getPort(), cleanup, s3, iam);
    }

    private static RedshiftRoleCaller signedInAs(String accessKeyId) {
        return new RedshiftRoleCaller(CLUSTER_ACCOUNT, List.of(), null, null, accessKeyId);
    }

    private static CopyStatementParser.S3CopyFrom copy(String bucket) {
        return (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://" + bucket + "/data/' IAM_ROLE 'SESSION' CSV");
    }

    private List<String> copiedKeys(String bucket, RedshiftRoleCaller caller) {
        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(copy(bucket), s3, iam, caller);
        S3CopySimulator.releaseCopySession(input);
        return input.keys();
    }

    private void assertRefused(String bucket, RedshiftRoleCaller caller, String message) {
        S3CopySimulator.S3TransferException refused = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> copiedKeys(bucket, caller));
        assertEquals("42501", refused.sqlState(), refused.getMessage());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private EnforcementFixtures.SignedSession roleSession(String name, List<String> actions) {
        String roleArn = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), CLUSTER_ACCOUNT, "/", name,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + CLUSTER_ACCOUNT + "\"}"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", actions, "*")));
        return EnforcementFixtures.assumeRoleForSigning(endpoint.getPort(), roleArn, "analyst");
    }

    private String userKey(String name, List<String> actions) {
        String auth = EnforcementFixtures.auth(USER_ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth, name, "s3",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", actions, "*")));
        return accessKeyId;
    }

    @Test
    void copyUsesTheRoleSessionsPermissionsUntilTheSessionEnds() {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        fixture.createBucketAs(CLUSTER_ACCOUNT, bucket);
        fixture.putObjectAs(CLUSTER_ACCOUNT, bucket, "data/part1.csv", "1\n");
        EnforcementFixtures.SignedSession reader = roleSession(EnforcementFixtures.uniqueName("reader"),
                List.of("s3:ListBucket", "s3:GetObject"));
        EnforcementFixtures.SignedSession other = roleSession(EnforcementFixtures.uniqueName("other"),
                List.of("sqs:SendMessage"));

        assertEquals(List.of("data/part1.csv"), copiedKeys(bucket, signedInAs(reader.accessKeyId())));
        assertEquals(List.of("data/part1.csv"), copiedKeys(bucket, signedInAs(reader.accessKeyId())));
        assertRefused(bucket, signedInAs(other.accessKeyId()), "S3 access denied");

        iam.unregisterSession(CLUSTER_ACCOUNT, reader.accessKeyId());
        assertRefused(bucket, signedInAs(reader.accessKeyId()), "have expired or are no longer active");
    }

    @Test
    void sessionNeedsAConnectionOfAnIamIdentityAndNoChain() {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        assertRefused(bucket, signedInAs(null), "IAM-federated identity");

        CopyStatementParser.S3CopyFrom chained = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://" + bucket + "/data/' IAM_ROLE 'SESSION,arn:aws:iam::000000000000:role/r' CSV");
        S3CopySimulator.S3TransferException refused = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(chained, s3, iam, signedInAs("ASIA123")));
        assertEquals("42501", refused.sqlState());
    }

    @Test
    void copyLoadsAnotherAccountsBucketAsAUserOnceItsPolicyAllows() throws Exception {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        String user = EnforcementFixtures.uniqueName("loader");
        RedshiftRoleCaller caller = signedInAs(userKey(user, List.of("s3:ListBucket", "s3:GetObject")));
        fixture.createBucketAs(BUCKET_ACCOUNT, bucket);
        fixture.putObjectAs(BUCKET_ACCOUNT, bucket, "data/part1.csv", "10\n");

        assertRefused(bucket, caller, "S3 access denied");

        fixture.allowReadAs(BUCKET_ACCOUNT, bucket, "arn:aws:iam::" + USER_ACCOUNT + ":user/" + user);
        ByteArrayOutputStream copied = new ByteArrayOutputStream();
        CopyJobRunnerTest.withBackend(copied, new ArrayList<>(), sql -> sql.contains("pg_attribute")
                ? List.of(Arrays.asList("id", null, "23", null)) : List.of(), backend ->
                assertEquals(1L, CopyEtlLoader.execute(backend, copy(bucket), s3, iam, caller, false)));
        assertEquals("10\n", copied.toString(StandardCharsets.UTF_8));
    }

    @Test
    void identityPolicySeesACallRedshiftForwards() {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        fixture.createBucketAs(CLUSTER_ACCOUNT, bucket);
        fixture.putObjectAs(CLUSTER_ACCOUNT, bucket, "data/part1.csv", "1\n");

        assertEquals(List.of("data/part1.csv"), copiedKeys(bucket, signedInAs(userKeyWithPolicy(FORWARDED_ONLY))));
        assertRefused(bucket, signedInAs(userKeyWithPolicy(DIRECT_ONLY)), "S3 access denied");
    }

    @Test
    void bucketPolicySeesACallRedshiftForwards() {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        RedshiftRoleCaller caller = signedInAs(userKey(EnforcementFixtures.uniqueName("loader"),
                List.of("s3:ListBucket", "s3:GetObject")));
        fixture.createBucketAs(BUCKET_ACCOUNT, bucket);
        fixture.putObjectAs(BUCKET_ACCOUNT, bucket, "data/part1.csv", "1\n");

        putBucketPolicy(bucket, FORWARDED_ONLY);
        assertEquals(List.of("data/part1.csv"), copiedKeys(bucket, caller));
        putBucketPolicy(bucket, DIRECT_ONLY);
        assertRefused(bucket, caller, "S3 access denied");
    }

    @Test
    void keysTheStatementNamesStayADirectCall() {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        fixture.createBucketAs(CLUSTER_ACCOUNT, bucket);
        fixture.putObjectAs(CLUSTER_ACCOUNT, bucket, "data/part1.csv", "1\n");
        String accessKeyId = userKeyWithPolicy(DIRECT_ONLY);
        String secret = RequestScopes.callAs(CLUSTER_ACCOUNT, () -> iam.findSecretKey(accessKeyId).orElseThrow());
        CopyStatementParser.S3CopyFrom withKeys = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://" + bucket + "/data/' ACCESS_KEY_ID '" + accessKeyId + "' SECRET_ACCESS_KEY '"
                        + secret + "' CSV");

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(withKeys, s3, iam, signedInAs(null));
        S3CopySimulator.releaseCopySession(input);
        assertEquals(List.of("data/part1.csv"), input.keys());
    }

    @Test
    void accountRootKeysAreRefusedAsNoUserOrRole() {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        assertRefused(bucket, signedInAs("test"), "needs an IAM user or role");
        assertRefused(bucket, signedInAs(CLUSTER_ACCOUNT), "needs an IAM user or role");
    }

    @Test
    void copyReadsTheObjectsAManifestNames() {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        fixture.createBucketAs(CLUSTER_ACCOUNT, bucket);
        fixture.putObjectAs(CLUSTER_ACCOUNT, bucket, "data/part1.csv", "1\n");
        fixture.putObjectAs(CLUSTER_ACCOUNT, bucket, "load.manifest",
                "{\"entries\":[{\"url\":\"s3://" + bucket + "/data/part1.csv\",\"mandatory\":true}]}");
        CopyStatementParser.S3CopyFrom copy = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://" + bucket + "/load.manifest' IAM_ROLE 'SESSION' CSV MANIFEST");

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(copy, s3, iam,
                signedInAs(userKeyWithPolicy(FORWARDED_ONLY)));
        S3CopySimulator.releaseCopySession(input);
        assertEquals(List.of("data/part1.csv"), input.keys());

        S3CopySimulator.S3TransferException refused = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(copy, s3, iam, signedInAs(userKeyWithPolicy(DIRECT_ONLY))));
        assertEquals("42501", refused.sqlState());
    }

    @Test
    void unloadCleansThePathAndWritesAManifestOnlyWithTheIdentitysPermissions() throws Exception {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        fixture.createUnloadBucketAs(USER_ACCOUNT, bucket);
        CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('SELECT 1') TO 's3://" + bucket + "/out/' IAM_ROLE 'SESSION' CLEANPATH MANIFEST");

        RedshiftRoleCaller noDelete = signedInAs(userKey(EnforcementFixtures.uniqueName("writer"),
                List.of("s3:ListBucket", "s3:PutObject")));
        S3CopySimulator.S3TransferException refused = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> unload(unload, noDelete));
        assertEquals("42501", refused.sqlState());
        assertTrue(fixture.staleObjectExists(USER_ACCOUNT, bucket));

        unload(unload, signedInAs(userKey(EnforcementFixtures.uniqueName("cleaner"),
                List.of("s3:ListBucket", "s3:PutObject", "s3:DeleteObject"))));
        assertFalse(fixture.staleObjectExists(USER_ACCOUNT, bucket));
        for (String key : List.of("out/0000_part_00", "out/manifest")) {
            assertEquals(USER_ACCOUNT, RequestScopes.callAs(USER_ACCOUNT,
                    () -> s3.getObject(bucket, key).getUploadingAccountId()), key);
        }
    }

    private void unload(CopyStatementParser.S3Unload unload, RedshiftRoleCaller caller) throws Exception {
        try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(unload, s3, iam, caller, null)) {
            collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
            collector.complete();
        }
    }

    private String userKeyWithPolicy(String condition) {
        String auth = EnforcementFixtures.auth(CLUSTER_ACCOUNT, "iam");
        String name = EnforcementFixtures.uniqueName("conditional");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth, name, "s3", EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Action":["s3:ListBucket","s3:GetObject"],"Resource":"*","Condition":%s}"""
                .formatted(condition)));
        return accessKeyId;
    }

    private void putBucketPolicy(String bucket, String condition) {
        RequestScopes.runAs(BUCKET_ACCOUNT, () -> s3.putBucketPolicy(bucket, EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                "Action":["s3:ListBucket","s3:GetObject"],
                "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"],"Condition":%s}"""
                .formatted(USER_ACCOUNT, bucket, bucket, condition))));
    }

    @Test
    void unloadWritesAsTheUsersAccount() throws Exception {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        RedshiftRoleCaller caller = signedInAs(userKey(EnforcementFixtures.uniqueName("writer"),
                List.of("s3:ListBucket", "s3:PutObject")));
        fixture.createBucketAs(USER_ACCOUNT, bucket);
        CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('SELECT 1') TO 's3://" + bucket + "/out/' IAM_ROLE 'SESSION'");

        unload(unload, caller);

        assertEquals(USER_ACCOUNT, RequestScopes.callAs(USER_ACCOUNT,
                () -> s3.getObject(bucket, "out/0000_part_00").getUploadingAccountId()));
    }
}
