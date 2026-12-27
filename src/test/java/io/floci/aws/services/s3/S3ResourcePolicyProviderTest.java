package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The bucket-policy lookup is on the authorization path: a bucket ARN whose partition the
 * provider does not recognise finds no policy, which silently flips an allow or a deny.
 */
class S3ResourcePolicyProviderTest {

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void bucketIsExtractedFromAnS3ArnInEveryPartition(PartitionCase partitionCase) {
        String prefix = "arn:" + partitionCase.partition() + ":s3:::";
        assertEquals("audit-source", S3ResourcePolicyProvider.extractBucketName(prefix + "audit-source"));
        assertEquals("audit-source", S3ResourcePolicyProvider.extractBucketName(prefix + "audit-source/documents/hello.txt"));
        assertEquals("*", S3ResourcePolicyProvider.extractBucketName(prefix + "*"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"arn:aws:lambda:us-east-1:000000000000:function:f", "audit-source", "arn:aws:s3"})
    void nonS3ArnsYieldNoBucket(String value) {
        assertNull(S3ResourcePolicyProvider.extractBucketName(value));
    }

    @Test
    void resolveResourceArnNamesAnExistingBucketInItsOwnPartition() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.bucketPartition("commercial-bucket")).thenReturn("aws");
        S3ResourcePolicyProvider provider = withoutAccessPoints(s3Service);

        assertEquals("arn:aws:s3:::commercial-bucket/documents/hello.txt",
                provider.resolveResourceArn("s3", "arn:aws-cn:s3:::commercial-bucket/documents/hello.txt"));
        assertEquals("arn:aws:s3:::commercial-bucket",
                provider.resolveResourceArn("s3", "arn:aws-cn:s3:::commercial-bucket"));
    }

    @Test
    void aBucketIsInTheRegionS3KeepsForIt() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.findBucketRegion("bucket")).thenReturn(Optional.of("eu-west-1"));
        S3ResourcePolicyProvider provider = withoutAccessPoints(s3Service);

        assertEquals("eu-west-1", provider.resourceRegion("s3", "arn:aws:s3:::bucket/a/key.txt"));
        assertEquals("eu-west-1", provider.resourceRegion("s3", "arn:aws:s3:::bucket"));
        assertNull(provider.resourceRegion("s3", "arn:aws:s3:::missing"));
        assertNull(provider.resourceRegion("s3", "arn:aws:s3:::*"));
        assertNull(provider.resourceRegion("sqs", "arn:aws:s3:::bucket"));
    }

    @Test
    void resolveResourceArnLeavesWildcardsAndOtherServicesAlone() {
        S3ResourcePolicyProvider provider = withoutAccessPoints(mock(S3Service.class));

        assertEquals("arn:aws-cn:s3:::*", provider.resolveResourceArn("s3", "arn:aws-cn:s3:::*"));
        assertEquals("arn:aws-cn:sqs:cn-north-1:000000000000:q",
                provider.resolveResourceArn("sqs", "arn:aws-cn:sqs:cn-north-1:000000000000:q"));
    }

    /**
     * The regional form an S3 Control tagging route names is the caller's own naming of the
     * resource, which the tagging operations' own request pattern and the AWS CLI examples use,
     * so it is kept as written: rewriting it into the global form would deny a policy written
     * against the regional form, and would read its resource part as a bucket named bucket
     * with the real name as its key.
     */
    @Test
    void controlTaggingArnsKeepTheBucketTheyName() {
        assertEquals("audit-source", S3ResourcePolicyProvider.extractBucketName(
                "arn:aws:s3:us-east-1:000000000000:bucket/audit-source"));
        assertEquals("audit-source", S3ResourcePolicyProvider.extractBucketName(
                "arn:aws-cn:s3:cn-north-1:000000000000:bucket/audit-source"));

        S3ResourcePolicyProvider provider = withoutAccessPoints(mock(S3Service.class));
        assertEquals("arn:aws:s3:us-east-1:000000000000:bucket/audit-source",
                provider.resolveResourceArn("s3", "arn:aws:s3:us-east-1:000000000000:bucket/audit-source"));
        assertEquals("arn:aws-cn:s3:cn-north-1:000000000000:bucket/audit-source",
                provider.resolveResourceArn("s3", "arn:aws-cn:s3:cn-north-1:000000000000:bucket/audit-source"));
    }

    /**
     * The provider reads ARNs that are already decoded, so it never decodes: an object key
     * carrying a plus sign or a literal percent sequence keeps its bytes before IAM checks it.
     */
    @Test
    void anObjectKeyIsNotDecodedAgainBeforeThePolicyCheck() {
        assertEquals("example", S3ResourcePolicyProvider.extractBucketName(
                "arn:aws:s3:::example/a+b.txt"));
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.bucketPartition("example")).thenReturn("aws");
        S3ResourcePolicyProvider provider = withoutAccessPoints(s3Service);
        assertEquals("arn:aws:s3:::example/a+b.txt",
                provider.resolveResourceArn("s3", "arn:aws:s3:::example/a+b.txt"));
        assertEquals("arn:aws:s3:::example/report%20file.txt",
                provider.resolveResourceArn("s3", "arn:aws:s3:::example/report%20file.txt"));
    }

    /**
     * A regional tagging ARN's policy is looked up in the account the ARN names, the same
     * account whose bucket the handler reads and writes, so a caller in one account cannot be
     * governed by the bucket policy of its own same-named bucket when the ARN names another
     * account's.
     */
    @Test
    void controlTaggingArnsLookTheBucketPolicyUpInTheAccountTheyName() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.findBucketPolicyInfoForAccount("222222222222", "audit-source"))
                .thenReturn(Optional.of(new S3Service.BucketPolicyInfo("{}", "222222222222")));
        S3ResourcePolicyProvider provider = withoutAccessPoints(s3Service);

        List<ResourcePolicy> policies = provider.getResourcePolicies("s3",
                "arn:aws:s3:us-east-1:222222222222:bucket/audit-source");

        assertEquals(1, policies.size());
        assertEquals("222222222222", policies.getFirst().ownerAccountId());
        verify(s3Service).findBucketPolicyInfoForAccount("222222222222", "audit-source");
        verify(s3Service, never()).findBucketPolicyInfo("audit-source");
    }

    /**
     * An ACL grant names the caller's account, never the caller, so the request is decided as a policy naming the
     * account decides it. A request naming a version is decided by that version's ACL, and an object key holding a
     * {@code *}, which S3 accepts, by its own. A wildcard bucket, a regional tagging ARN or a request of no known
     * account names no ACL.
     */
    @Test
    void anAclGrantNamesTheCallersAccount() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.aclGrantsAccount("bucket", "a/key.txt", null, "s3:GetObject", "222222222222")).thenReturn(true);
        when(s3Service.aclGrantsAccount("bucket", "a/key.txt", "v1", "s3:GetObjectVersion", "222222222222"))
                .thenReturn(true);
        when(s3Service.aclGrantsAccount("bucket", null, null, "s3:ListBucket", "222222222222")).thenReturn(true);
        S3ResourcePolicyProvider provider = withoutAccessPoints(s3Service);
        String account = IamGlobalConditionKeys.key(IamGlobalConditionKeys.ValueSource.PRINCIPAL_ACCOUNT);
        Map<String, List<String>> caller = Map.of(account, List.of("222222222222"));
        Map<String, List<String>> versioned = new HashMap<>(S3ObjectActions.versionConditions("s3:GetObjectVersion",
                "v1"));
        versioned.put(account, List.of("222222222222"));

        assertEquals(List.of("222222222222"),
                provider.grantees("arn:aws:s3:::bucket/a/key.txt", "s3:GetObject", caller, null));
        assertEquals(List.of("222222222222"),
                provider.grantees("arn:aws:s3:::bucket/a/key.txt", "s3:GetObjectVersion", versioned, null));
        assertEquals(List.of("222222222222"), provider.grantees("arn:aws:s3:::bucket", "s3:ListBucket", caller, null));
        assertEquals(List.of(), provider.grantees("arn:aws:s3:::bucket/a/key.txt", "s3:PutObject", caller, null));

        S3Service grantingAll = mock(S3Service.class);
        when(grantingAll.aclGrantsAccount(anyString(), any(), any(), anyString(), anyString())).thenReturn(true);
        S3ResourcePolicyProvider granting = withoutAccessPoints(grantingAll);
        assertEquals(List.of(), granting.grantees("arn:aws:s3:::bucket/a/key.txt", "s3:GetObject", Map.of(), null));
        assertEquals(List.of("222222222222"),
                granting.grantees("arn:aws:s3:::bucket/a*b.txt", "s3:GetObject", caller, null));
        assertEquals(List.of(), granting.grantees("arn:aws:s3:::*", "s3:ListBucket", caller, null));
        assertEquals(List.of(), granting.grantees("*", "s3:ListAllMyBuckets", caller, null));
        assertEquals(List.of(), granting.grantees("arn:aws:s3:us-east-1:222222222222:bucket/bucket",
                "s3:GetBucketTagging", caller, null));
        verify(grantingAll).aclGrantsAccount(any(), any(), any(), any(), any());
    }

    @Test
    void aBucketRestrictingItsPublicPolicyRefusesTheAccountsItRestricts() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.restrictsAccount("bucket", "222222222222")).thenReturn(true);
        when(s3Service.restrictsAccount("111111111111", "tagged", "222222222222")).thenReturn(true);
        S3ResourcePolicyProvider provider = withoutAccessPoints(s3Service);

        assertTrue(provider.refuses("arn:aws:s3:::bucket", "s3:ListBucket", "222222222222"));
        assertTrue(provider.refuses("arn:aws:s3:::bucket/a/key.txt", "s3:GetObject", "222222222222"));
        assertTrue(provider.refuses("arn:aws:s3:us-east-1:111111111111:bucket/tagged", "s3:TagResource",
                "222222222222"));
        assertFalse(provider.refuses("arn:aws:s3:::bucket/a/key.txt", "s3:GetObject", "111111111111"));
        assertFalse(provider.refuses("arn:aws:s3:::tagged", "s3:TagResource", "222222222222"));
        assertFalse(provider.refuses("arn:aws:s3:::*", "s3:ListBucket", "222222222222"));
        assertFalse(provider.refuses("*", "s3:ListAllMyBuckets", "222222222222"));
        assertFalse(provider.refuses("arn:aws:sqs:us-east-1:222222222222:queue", "sqs:SendMessage", "222222222222"));
    }

    /**
     * A creation naming another account's bucket is answered as a name already taken, which no setting of that
     * bucket refuses, as no policy of it applies.
     */
    @Test
    void aBucketCreationIsNotRefusedByTheBucketItCollidesWith() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.restrictsAccount("bucket", "222222222222")).thenReturn(true);
        S3ResourcePolicyProvider provider = withoutAccessPoints(s3Service);

        assertFalse(provider.refuses("arn:aws:s3:::bucket", S3ObjectActions.forOperation("CreateBucket"),
                "222222222222"));
        assertTrue(provider.refuses("arn:aws:s3:::bucket", "s3:ListBucket", "222222222222"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anAccessPointAndAnObjectThroughItHaveTheAccessPointsPolicyAndOwner() {
        String point = "arn:aws:s3:us-east-1:111111111111:accesspoint/reports";
        S3AccessPoint accessPoint = new S3AccessPoint("reports", "111111111111", "us-east-1", "bucket",
                "222222222222", "reports-abc-s3alias", "Internet", null, null);
        accessPoint.setPolicy("{\"Statement\":[]}");
        S3AccessPointService service = mock(S3AccessPointService.class);
        when(service.findByArn(point)).thenReturn(Optional.of(accessPoint));
        when(service.shownPolicy(accessPoint)).thenCallRealMethod();
        Instance<S3AccessPointService> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(service);
        S3Service s3Service = mock(S3Service.class);
        S3ResourcePolicyProvider provider = new S3ResourcePolicyProvider(s3Service, instance);

        List<ResourcePolicy> expected = List.of(new ResourcePolicy("{\"Statement\":[]}", "111111111111"));
        assertEquals(expected, provider.getResourcePolicies("s3", point));
        assertEquals(expected, provider.getResourcePolicies("s3", point + "/object/q1/sales.csv"));
        assertEquals(List.of(), provider.getResourcePolicies("s3",
                "arn:aws:s3:us-east-1:111111111111:accesspoint/missing"));
        // Read as a bucket's, the ARN would name a bucket called "accesspoint", minted again in its partition.
        assertEquals("", S3ResourcePolicyProvider.extractBucketName(AwsArnUtils.parse(point)));
        assertEquals(point, provider.resolveResourceArn("s3", point));
        verify(s3Service, never()).findBucketPolicyInfo(anyString());
    }

    /**
     * RestrictPublicBuckets "blocks all cross-account access to the access point or bucket" whose policy is public: a
     * request through an access point is refused on the access point's own setting and policy, not its bucket's.
     */
    @Test
    @SuppressWarnings("unchecked")
    void anAccessPointRestrictingItsPublicPolicyRefusesTheAccountsItRestricts() {
        String point = "arn:aws:s3:us-east-1:111111111111:accesspoint/reports";
        S3AccessPoint accessPoint = new S3AccessPoint("reports", "111111111111", "us-east-1", "bucket",
                "111111111111", "reports-abc-s3alias", "Internet", null, null);
        S3AccessPointService service = mock(S3AccessPointService.class);
        when(service.findByArn(point)).thenReturn(Optional.of(accessPoint));
        when(service.restrictsAccount(accessPoint, "222222222222")).thenReturn(true);
        Instance<S3AccessPointService> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(service);
        S3Service s3Service = mock(S3Service.class);
        S3ResourcePolicyProvider provider = new S3ResourcePolicyProvider(s3Service, instance);

        assertTrue(provider.refuses(point, "s3:ListBucket", "222222222222"));
        assertTrue(provider.refuses(point + "/object/a/key.txt", "s3:GetObject", "222222222222"));
        assertFalse(provider.refuses(point + "/object/a/key.txt", "s3:GetObject", "111111111111"));
        assertFalse(provider.refuses("arn:aws:s3:us-east-1:111111111111:accesspoint/missing", "s3:ListBucket",
                "222222222222"));
        verify(s3Service, never()).restrictsAccount(anyString(), anyString());
    }

    /** A provider over {@code s3Service} whose access point service does not resolve, as with none running. */
    @SuppressWarnings("unchecked")
    private static S3ResourcePolicyProvider withoutAccessPoints(S3Service s3Service) {
        return new S3ResourcePolicyProvider(s3Service, mock(Instance.class));
    }
}
