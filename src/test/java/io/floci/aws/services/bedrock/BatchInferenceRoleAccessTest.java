package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a batch inference job's role is asked for: the trust of the job's own service for the job, and each read and
 * write as S3 decides the same request signed by the role, with the encryption a write sends and the KMS key the
 * object is under.
 */
class BatchInferenceRoleAccessTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/batch";
    private static final String JOB = "arn:aws:bedrock:us-west-2:000000000000:model-invocation-job/abcdefghijkl";
    private static final String KEY_ACCOUNT = "111122223333";

    private final ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final S3Service s3 = mock(S3Service.class);
    private final IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
    private final BatchInferenceRoleAccess access = new BatchInferenceRoleAccess(serviceRoles, roleAccess, s3,
            conditionContext);
    private final ModelInvocationJob job = new ModelInvocationJob();

    @BeforeEach
    void job() {
        job.setJobArn(JOB);
        job.setRoleArn(ROLE);
        when(serviceRoles.enforces()).thenReturn(true);
        when(s3.bucketPartition("in-bucket")).thenReturn("aws");
        when(s3.findBucketRegion("in-bucket")).thenReturn(Optional.of("us-east-1"));
    }

    @Test
    void theRoleIsAssumedByTheJobsOwnServiceForTheJob() {
        when(serviceRoles.refusal(ROLE, "000000000000", "bedrock.amazonaws.com", JOB, List.of()))
                .thenReturn(Optional.of("untrusted"));

        assertEquals(Optional.of("untrusted"), access.trustRefusal(job));
    }

    @Test
    void aReadIsTheObjectsGetInTheBucketsRegion() {
        when(roleAccess.resourceRefusal(ROLE, "s3:GetObject", "arn:aws:s3:::in-bucket/in.jsonl", "us-east-1",
                Map.of())).thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), access.readRefusal(job, "in-bucket", "in.jsonl"));
    }

    /**
     * The key decided is the one the object the job opened is under, by the check of a request S3 makes to KMS for the
     * role, which refuses a key KMS no longer acts on as well.
     */
    @Test
    void aReadOfAnObjectUnderAKmsKeyNeedsWhatS3AsksKmsForIt() {
        S3Object object = new S3Object();
        object.setBucketName("in-bucket");
        object.setKey("in.jsonl");
        when(s3.objectKmsKey(object)).thenReturn(
                new S3Service.NamedKmsKey("key-id", KEY_ACCOUNT, "us-east-1", "in-bucket", "in.jsonl", false, null));
        String decrypt = IamAuthorizedActions.forwarded("s3:GetObject").getFirst().action();
        when(roleAccess.forwardedRequestCheck(ROLE)).thenReturn((calledVia, use, name, account, region, request) ->
                use.action().equals(decrypt) && name.equals("key-id") && account.equals(KEY_ACCOUNT)
                        && region.equals("us-east-1") ? Optional.of("no key") : Optional.empty());

        assertEquals(Optional.of("no key"), access.readKeyRefusal(job, object));
        verify(s3, never()).objectKmsKey("in-bucket", "in.jsonl", null);
    }

    /**
     * A write offers the keys its encryption headers carry, as the request condition key table reads them, with the
     * KMS key they name found in the role's account and the bucket's Region.
     */
    @Test
    void aWriteUnderAKmsKeyOffersTheKeysOfItsEncryptionHeaders() {
        Map<String, List<String>> carried = S3ObjectActions.objectCreationConditions("s3:PutObject",
                S3Service.encryptionHeaders(BatchInferenceStorage.KMS_ENCRYPTION, "key-id")::get);
        Map<String, List<String>> found = Map.of("found", List.of("key-arn"));
        when(conditionContext.withFoundResourceArns("s3:PutObject", carried, "000000000000", "us-east-1"))
                .thenReturn(found);
        when(roleAccess.resourceRefusal(ROLE, "s3:PutObject", "arn:aws:s3:::in-bucket/out", "us-east-1", found))
                .thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), access.writeRefusal(job, "in-bucket", "out", "key-id"));
    }

    @Test
    void aWriteNamingNoKeyOffersNoEncryptionKeys() {
        when(roleAccess.resourceRefusal(ROLE, "s3:PutObject", "arn:aws:s3:::in-bucket/out", "us-east-1", Map.of()))
                .thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), access.writeRefusal(job, "in-bucket", "out", null));
    }

    @Test
    void aFolderIsListedWithItsPrefix() {
        when(roleAccess.resourceRefusal(ROLE, "s3:ListBucket", "arn:aws:s3:::in-bucket", "us-east-1",
                Map.of("s3:prefix", List.of("records/")))).thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), access.listRefusal(job, "in-bucket", "records/"));
    }

    @Test
    void nothingIsAskedWithEnforcementOff() {
        when(serviceRoles.enforces()).thenReturn(false);

        assertEquals(Optional.empty(), access.readRefusal(job, "in-bucket", "in.jsonl"));
        assertEquals(Optional.empty(), access.listRefusal(job, "in-bucket", ""));
        assertEquals(Optional.empty(), access.writeRefusal(job, "in-bucket", "out", null));
        assertEquals(Optional.empty(), access.readKeyRefusal(job, new S3Object()));
        verify(roleAccess, never()).resourceRefusal(anyString(), anyString(), anyString(), anyString(), any());
        verify(roleAccess, never()).forwardedRequestCheck(anyString());
    }
}
