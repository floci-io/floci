package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.S3RequestSigner;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Role chains from a role in the cluster's account to a role in another account, the buckets they reach, and an
 * UNLOAD run through one, for the tests that vary who owns the bucket and how its name resolves.
 */
public final class RedshiftRoleChainFixture {

    static final String CLUSTER_ACCOUNT = "000000000000";
    static final String ROLE_ACCOUNT = "000000000972";

    private static final String STALE_KEY = "out/stale.txt";
    private static final String PART_KEY = "out/0000_part_00";
    private static final String MANIFEST_KEY = "out/manifest";

    private final int port;
    private final PartitionCleanup cleanup;
    private final S3Service s3;
    private final IamService iam;

    public RedshiftRoleChainFixture(int port, PartitionCleanup cleanup, S3Service s3, IamService iam) {
        this.port = port;
        this.cleanup = cleanup;
        this.s3 = s3;
        this.iam = iam;
    }

    /** A chain whose first role is attached to the cluster and whose last role reaches the data. */
    public record RoleChain(String firstArn, String lastArn) {

        public String value() {
            return firstArn + "," + lastArn;
        }

        RedshiftRoleCaller caller() {
            return new RedshiftRoleCaller(CLUSTER_ACCOUNT, List.of(firstArn));
        }
    }

    /** Creates both roles of a chain, the last one allowed {@code s3Actions} on every resource. */
    RoleChain createChain(String name, String suffix, List<String> s3Actions) {
        return createChain(cleanup, port, ROLE_ACCOUNT, name, suffix, s3Actions);
    }

    /** Creates both roles of a chain, the last one in {@code lastAccount} and allowed {@code actions} on every resource. */
    public static RoleChain createChain(PartitionCleanup cleanup, int port, String lastAccount, String name,
                                        String suffix, List<String> actions) {
        String lastName = name + "-last-" + suffix;
        String lastArn = "arn:aws:iam::" + lastAccount + ":role/" + lastName;
        String firstArn = EnforcementFixtures.createRole(cleanup, port, CLUSTER_ACCOUNT, "/",
                name + "-first-" + suffix,
                EnforcementFixtures.trustPolicy("{\"Service\":\"redshift.amazonaws.com\"}"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "sts:AssumeRole", lastArn)));
        EnforcementFixtures.createRole(cleanup, port, lastAccount, "/", lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + firstArn + "\"}"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", actions, "*")));
        return new RoleChain(firstArn, lastArn);
    }

    public void createBucketAs(String accountId, String bucket) {
        RequestScopes.runAs(accountId, () -> {
            s3.createBucket(bucket, "us-east-1");
            cleanup.register(() -> RequestScopes.runAs(accountId, () -> {
                s3.deleteObjectsWithPrefix(bucket, "", key -> { });
                s3.deleteBucket(bucket);
            }));
        });
    }

    public void putObjectAs(String accountId, String bucket, String key, String content) {
        RequestScopes.runAs(accountId, () ->
                s3.putObject(bucket, key, content.getBytes(StandardCharsets.UTF_8), "text/plain", Map.of()));
    }

    /** Replaces the policy of {@code accountId}'s bucket with one that lets {@code roleArn} list and read it. */
    public void allowReadAs(String accountId, String bucket, String roleArn) {
        RequestScopes.runAs(accountId, () -> s3.putBucketPolicy("s3:PutBucketPolicy", bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                "Action":["s3:ListBucket","s3:GetObject"],
                "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"]}]}""".formatted(roleArn, bucket, bucket)));
    }

    /** Creates a bucket holding an object under the UNLOAD prefix, for CLEANPATH to delete. */
    void createUnloadBucketAs(String accountId, String bucket) {
        createBucketAs(accountId, bucket);
        putObjectAs(accountId, bucket, STALE_KEY, "stale");
    }

    boolean staleObjectExists(String bucketAccount, String bucket) {
        return objectExists(bucketAccount, bucket, STALE_KEY);
    }

    /** Prepares an UNLOAD with CLEANPATH and MANIFEST in the request scope current when it is called. */
    S3CopySimulator.UnloadCollector prepareUnload(String bucket, RoleChain chain) {
        CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('SELECT 1') TO 's3://" + bucket + "/out/' IAM_ROLE '" + chain.value()
                        + "' CLEANPATH MANIFEST");
        assertNotNull(unload);
        return S3CopySimulator.prepareUnload(unload, s3, iam, chain.caller(), null);
    }

    /**
     * Lets the chain's last role into the bucket, runs an UNLOAD from the cluster's account, and checks that it
     * replaced the stale object with a part and a manifest written by the last role's account.
     */
    void assertUnloadWritesAsLastRole(String bucketAccount, S3RequestSigner bucketOwner, String bucket,
                                      RoleChain chain) throws Exception {
        EnforcementFixtures.putBucketPolicy(port, bucketOwner, bucket, "Allow", "s3:*", chain.lastArn());
        RequestScopes.callAsChecked(CLUSTER_ACCOUNT, () -> {
            try (S3CopySimulator.UnloadCollector collector = prepareUnload(bucket, chain)) {
                collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
                collector.complete();
            }
            return null;
        });

        assertFalse(staleObjectExists(bucketAccount, bucket));
        assertWrittenByLastRole(bucketAccount, bucket, PART_KEY);
        assertWrittenByLastRole(bucketAccount, bucket, MANIFEST_KEY);
    }

    private void assertWrittenByLastRole(String bucketAccount, String bucket, String key) {
        assertTrue(objectExists(bucketAccount, bucket, key), key);
        assertEquals(ROLE_ACCOUNT, RequestScopes.callAs(bucketAccount,
                () -> s3.getObject(bucket, key).getUploadingAccountId()), key);
    }

    private boolean objectExists(String bucketAccount, String bucket, String key) {
        return RequestScopes.callAs(bucketAccount, () -> s3.objectExists(bucket, key));
    }
}
