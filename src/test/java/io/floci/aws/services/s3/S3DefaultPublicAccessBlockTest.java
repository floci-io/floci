package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.PublicAccessTrustedKeys;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.CopyObjectOptions;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Since April 2023 AWS creates every bucket with all four Block Public Access settings on, so
 * GetPublicAccessBlock on a bucket nobody configured returns them rather than a 404. Only a bucket
 * whose configuration was deleted answers NoSuchPublicAccessBlockConfiguration.
 */
class S3DefaultPublicAccessBlockTest {

    private static final String ALL_USERS_GROUP_URI = S3AclPolicyTest.ALL_USERS_GROUP_URI;
    private static final String OBJECT_WRITER =
            "<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>";

    @TempDir
    Path tempDir;

    private S3Service s3Service;

    @BeforeEach
    void setUp() {
        s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"), false);
    }

    @Test
    void newBucketReportsAllFourSettingsBlocked() {
        s3Service.createBucket("fresh", "us-east-1");

        S3BlockPublicAccessSettings settings = S3BlockPublicAccessSettings.parse(s3Service.getPublicAccessBlock("fresh"));

        assertEquals(new S3BlockPublicAccessSettings(true, true, true, true), settings);
    }

    @Test
    void deletingTheConfigurationLeavesNothingToRead() {
        s3Service.createBucket("deleted", "us-east-1");
        s3Service.deletePublicAccessBlock("deleted");

        AwsException e = assertThrows(AwsException.class, () -> s3Service.getPublicAccessBlock("deleted"));

        assertEquals("NoSuchPublicAccessBlockConfiguration", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void anExplicitConfigurationReplacesTheDefault() {
        s3Service.createBucket("custom", "us-east-1");
        String xml = "<PublicAccessBlockConfiguration><BlockPublicAcls>false</BlockPublicAcls>"
                + "<IgnorePublicAcls>false</IgnorePublicAcls><BlockPublicPolicy>false</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>false</RestrictPublicBuckets></PublicAccessBlockConfiguration>";
        s3Service.putPublicAccessBlock("custom", xml);

        assertEquals(xml, s3Service.getPublicAccessBlock("custom"));
    }

    @Test
    void theDefaultIsReportedNotStored() {
        Bucket bucket = s3Service.createBucket("report-only", "us-east-1");

        assertEquals(null, bucket.getPublicAccessBlockConfiguration());
    }

    /**
     * "Setting BlockPublicPolicy for a bucket [...] also causes Amazon S3 to reject calls to PutAccessPointPolicy for
     * all of the bucket's same-account access points": a bucket nobody configured blocks them for its own account's
     * access points, not another account's, and no longer once its configuration is deleted. An access point of one
     * account on another account's bucket reads no bucket at all, not the same-named bucket of its own account.
     */
    @Test
    void aBucketBlocksPublicPoliciesOfItsOwnAccountsAccessPoints() {
        s3Service.createBucket("pointed", "us-east-1");

        assertTrue(s3Service.sameAccountBucketBlockPublicAccess("pointed", "000000000000", "000000000000")
                .blockPublicPolicy());
        assertFalse(s3Service.sameAccountBucketBlockPublicAccess("pointed", "000000000000", "111111111111")
                .blockPublicPolicy());
        assertFalse(s3Service.sameAccountBucketBlockPublicAccess("pointed", "111111111111", "000000000000")
                .blockPublicPolicy());
        assertFalse(s3Service.sameAccountBucketBlockPublicAccess("no-such-bucket", "000000000000", "000000000000")
                .blockPublicPolicy());

        s3Service.deletePublicAccessBlock("pointed");
        assertFalse(s3Service.sameAccountBucketBlockPublicAccess("pointed", "000000000000", "000000000000")
                .blockPublicPolicy());
    }

    @Test
    void aPublicPolicyIsRefusedOnABucketNobodyConfigured() {
        s3Service.createBucket("fresh-policy", "us-east-1");

        AwsException e = assertThrows(AwsException.class,
                () -> s3Service.putBucketPolicy("s3:PutBucketPolicy", "fresh-policy", publicPolicy("fresh-policy")));

        assertEquals("AccessDenied", e.getErrorCode());
        assertThrows(AwsException.class, () -> s3Service.getBucketPolicy("fresh-policy"));
    }

    @Test
    void aPolicyLimitedToTheAccountIsAcceptedOnAFreshBucket() {
        s3Service.createBucket("private-policy", "us-east-1");

        s3Service.putBucketPolicy("s3:PutBucketPolicy", "private-policy",
                policyFor("{\"AWS\":\"arn:aws:iam::000000000000:root\"}", "private-policy"));

        assertEquals(true, s3Service.getBucketPolicy("private-policy").contains("root"));
    }

    @Test
    void aPublicPolicyIsAcceptedOnceTheConfigurationIsExplicitlyOff() {
        s3Service.createBucket("explicit-off", "us-east-1");
        s3Service.putPublicAccessBlock("explicit-off", "<PublicAccessBlockConfiguration>"
                + "<BlockPublicAcls>false</BlockPublicAcls><IgnorePublicAcls>false</IgnorePublicAcls>"
                + "<BlockPublicPolicy>false</BlockPublicPolicy><RestrictPublicBuckets>false</RestrictPublicBuckets>"
                + "</PublicAccessBlockConfiguration>");

        s3Service.putBucketPolicy("s3:PutBucketPolicy", "explicit-off", publicPolicy("explicit-off"));

        assertEquals(true, s3Service.getBucketPolicy("explicit-off").contains("GetObject"));
    }

    @Test
    void aPublicPolicyIsAcceptedOnceTheConfigurationIsDeleted() {
        s3Service.createBucket("deleted-policy", "us-east-1");
        s3Service.deletePublicAccessBlock("deleted-policy");

        s3Service.putBucketPolicy("s3:PutBucketPolicy", "deleted-policy", publicPolicy("deleted-policy"));

        assertEquals(true, s3Service.getBucketPolicy("deleted-policy").contains("GetObject"));
    }

    @Test
    void aPublicBucketAclIsRefusedOnAnObjectWriterBucketNobodyConfigured() {
        s3Service.createBucket("object-writer", "us-east-1");
        s3Service.putBucketOwnershipControls("object-writer",
                "<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");

        AwsException e = assertThrows(AwsException.class, () -> s3Service.putBucketAcl("object-writer", null,
                "public-read", null, null, null, null, null));

        assertEquals("AccessDenied", e.getErrorCode());
        assertEquals(403, e.getHttpStatus());
    }

    @Test
    void aPublicBucketAclIsAcceptedOnceTheConfigurationIsDeleted() {
        s3Service.createBucket("object-writer-open", "us-east-1");
        s3Service.putBucketOwnershipControls("object-writer-open",
                "<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        s3Service.deletePublicAccessBlock("object-writer-open");

        s3Service.putBucketAcl("object-writer-open", null, "public-read", null, null, null, null, null);
    }

    /** BlockPublicAcls refuses a copy carrying a public ACL, as AWS's emulator does in its CopyObject handler. */
    @Test
    void aPublicAclOnACopyIsRefusedOnABucketNobodyConfigured() {
        s3Service.createBucket("copied", "us-east-1");
        s3Service.putBucketOwnershipControls("copied", OBJECT_WRITER);
        s3Service.putObject("copied", "source.txt", "source".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        AwsException refused = assertThrows(AwsException.class, () -> s3Service.copyObject("copied", "source.txt",
                "copied", "public.txt", new CopyObjectOptions().withAcl("public-read")));
        assertEquals("AccessDenied", refused.getErrorCode());

        s3Service.deletePublicAccessBlock("copied");
        s3Service.copyObject("copied", "source.txt", "copied", "public.txt",
                new CopyObjectOptions().withAcl("public-read"));
        assertTrue(s3Service.getObjectAcl("copied", "public.txt", null).contains(ALL_USERS_GROUP_URI));
    }

    /**
     * "Calls to GetBucketAcl and GetObjectAcl always return the effective permissions in place": while
     * IgnorePublicAcls is on, the ACL read back leaves out the public grant S3 ignores, and shows it once it is off.
     */
    @Test
    void anAclReadLeavesOutThePublicGrantsIgnorePublicAclsIgnores() {
        s3Service.createBucket("ignored", "us-east-1");
        s3Service.putBucketOwnershipControls("ignored", OBJECT_WRITER);
        s3Service.deletePublicAccessBlock("ignored");
        s3Service.putBucketAcl("ignored", null, "public-read", null, null, null, null, null);
        s3Service.putObject("ignored", "public.txt", "public".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        s3Service.putObjectAcl("ignored", "public.txt", null, null, "public-read", null, null, null, null, null);

        s3Service.putPublicAccessBlock("ignored", "<PublicAccessBlockConfiguration><IgnorePublicAcls>true"
                + "</IgnorePublicAcls></PublicAccessBlockConfiguration>");
        assertFalse(s3Service.getBucketAcl("ignored").contains(ALL_USERS_GROUP_URI));
        assertFalse(s3Service.getObjectAcl("ignored", "public.txt", null).contains(ALL_USERS_GROUP_URI));

        s3Service.putPublicAccessBlock("ignored", "<PublicAccessBlockConfiguration><IgnorePublicAcls>false"
                + "</IgnorePublicAcls></PublicAccessBlockConfiguration>");
        assertTrue(s3Service.getBucketAcl("ignored").contains(ALL_USERS_GROUP_URI));
        assertTrue(s3Service.getObjectAcl("ignored", "public.txt", null).contains(ALL_USERS_GROUP_URI));
    }

    private static String publicPolicy(String bucket) {
        return policyFor("\"*\"", bucket);
    }

    private static String policyFor(String principal, String bucket) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal
                + ",\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}";
    }

    @Test
    void repeatingCreateBucketKeepsAChangedConfiguration() {
        s3Service.createBucket("again", "us-east-1");
        s3Service.deletePublicAccessBlock("again");
        s3Service.createBucket("again", "us-east-1");

        assertThrows(AwsException.class, () -> s3Service.getPublicAccessBlock("again"));
    }

    @Test
    void everyWayTheTableRefusesACallIsOneTheRefusalsRead() {
        PublicAccessTrustedKeys.blockPublicAccessOf("s3").forEach(setting -> setting.refuses()
                .forEach((operation, scopes) -> assertTrue(S3BlockPublicAccessRefusals.SCOPES.containsAll(scopes),
                        setting.name() + " refuses " + operation + " " + scopes)));
    }
}
