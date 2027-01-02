package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which buckets a batch inference job may use: any there is, unless it names the account the bucket belongs to, and
 * only as far as its role lets Amazon Bedrock read and write them.
 */
class BatchInferenceStorageTest {

    private static final String OTHER_ACCOUNT = "555566667777";
    private static final String REFUSED = "The role arn:aws:iam::000000000000:role/batch is not authorized.";

    private final S3Service s3 = mock(S3Service.class);
    private final BatchInferenceRoleAccess roleAccess = mock(BatchInferenceRoleAccess.class);
    private final BatchInferenceStorage storage = new BatchInferenceStorage(s3, roleAccess);

    @Test
    void anotherAccountsBucketIsUsedUnlessTheJobNamesAThird() {
        when(s3.getBucketOwnerAccountId("out-bucket")).thenReturn(OTHER_ACCOUNT);

        assertDoesNotThrow(() -> storage.validate(job("")));
        assertDoesNotThrow(() -> storage.validate(job(",\"s3BucketOwner\":\"" + OTHER_ACCOUNT + "\"")));
        assertEquals("The output bucket out-bucket does not belong to the account 111122223333.",
                assertThrows(BatchInferenceFailure.class,
                        () -> storage.validate(job(",\"s3BucketOwner\":\"111122223333\""))).getMessage());
    }

    @Test
    void aBucketThatDoesNotExistFailsTheJob() {
        when(s3.getBucketOwnerAccountId("out-bucket")).thenThrow(new AwsException("NoSuchBucket", "none", 404));

        assertEquals("The output bucket out-bucket does not exist.",
                assertThrows(BatchInferenceFailure.class, () -> storage.validate(job(""))).getMessage());
    }

    @Test
    void aRoleBedrockMayNotAssumeFailsTheJobBeforeItsBucketsAreRead() {
        ModelInvocationJob job = job("");
        when(roleAccess.trustRefusal(job)).thenReturn(Optional.of(REFUSED));

        assertEquals(REFUSED, assertThrows(BatchInferenceFailure.class, () -> storage.validate(job)).getMessage());
        verify(s3, never()).getBucketOwnerAccountId(anyString());
    }

    @Test
    void aReadTheRoleIsRefusedFailsTheJobBeforeTheObjectIsOpened() {
        ModelInvocationJob job = job("");
        job.setInputDataConfig(JacksonConfig.jsonMapper().readTree(
                "{\"s3InputDataConfig\":{\"s3Uri\":\"s3://in-bucket/in.jsonl\"}}"));
        when(roleAccess.readRefusal(job, "in-bucket", "in.jsonl")).thenReturn(Optional.of(REFUSED));

        assertEquals("Could not read s3://in-bucket/in.jsonl: " + REFUSED,
                assertThrows(BatchInferenceFailure.class, () -> storage.read(job)).getMessage());
        verify(s3, never()).openObject(anyString(), anyString(), any());
    }

    /** The KMS key decided is the one of the object as the job opened it, whatever replaces it after. */
    @Test
    void aKeyTheRoleMayNotUseOnTheOpenedObjectFailsTheJob() {
        ModelInvocationJob job = job("");
        job.setInputDataConfig(JacksonConfig.jsonMapper().readTree(
                "{\"s3InputDataConfig\":{\"s3Uri\":\"s3://in-bucket/in.jsonl\"}}"));
        S3Object object = new S3Object();
        when(s3.getBucketOwnerAccountId("in-bucket")).thenReturn("000000000000");
        when(roleAccess.readRefusal(job, "in-bucket", "in.jsonl")).thenReturn(Optional.empty());
        when(s3.openObject("in-bucket", "in.jsonl", null))
                .thenReturn(new S3Service.ObjectRead(object, new ByteArrayInputStream(new byte[0])));
        when(roleAccess.readKeyRefusal(job, object)).thenReturn(Optional.of(REFUSED));

        assertEquals("Could not read s3://in-bucket/in.jsonl: " + REFUSED,
                assertThrows(BatchInferenceFailure.class, () -> storage.read(job)).getMessage());
    }

    @Test
    void aFolderTheRoleMayNotListFailsTheJobBeforeItIsListed() {
        ModelInvocationJob job = job("");
        job.setInputDataConfig(JacksonConfig.jsonMapper().readTree(
                "{\"s3InputDataConfig\":{\"s3Uri\":\"s3://in-bucket/records\"}}"));
        when(roleAccess.listRefusal(job, "in-bucket", "records/")).thenReturn(Optional.of(REFUSED));

        assertEquals("Could not list s3://in-bucket/records/: " + REFUSED,
                assertThrows(BatchInferenceFailure.class, () -> storage.read(job)).getMessage());
        verify(s3, never()).listObjects(anyString(), anyString(), any(), anyInt());
    }

    @Test
    void aWriteTheRoleIsRefusedFailsTheJobBeforeTheObjectIsWritten() {
        ModelInvocationJob job = job("");
        when(roleAccess.writeRefusal(eq(job), eq("out-bucket"), anyString(), isNull()))
                .thenReturn(Optional.of(REFUSED));

        BatchInferenceFailure failure = assertThrows(BatchInferenceFailure.class,
                () -> storage.write(job, "in.jsonl.out", new byte[0], "application/octet-stream"));
        assertEquals("Could not write s3://out-bucket/out/abcdefghijkl/in.jsonl.out: " + REFUSED, failure.getMessage());
        verify(s3, never()).putObject(any(), anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class));
    }

    /** The role writes the output, so the object records the role's account as the one that uploaded it. */
    @Test
    void anOutputIsWrittenAsTheRolesAccount() {
        ModelInvocationJob job = job("");
        job.setRoleArn("arn:aws:iam::" + OTHER_ACCOUNT + ":role/batch");
        when(s3.getBucketOwnerAccountId("out-bucket")).thenReturn("000000000000");
        when(roleAccess.writeRefusal(eq(job), eq("out-bucket"), anyString(), isNull())).thenReturn(Optional.empty());

        storage.write(job, "in.jsonl.out", new byte[0], "application/octet-stream");

        verify(s3).putObject(eq(OTHER_ACCOUNT), eq("out-bucket"), eq("out/abcdefghijkl/in.jsonl.out"),
                any(byte[].class), eq("application/octet-stream"), eq(Map.of()), any(PutObjectOptions.class));
    }

    private static ModelInvocationJob job(String owner) {
        ModelInvocationJob job = new ModelInvocationJob();
        job.setJobArn("arn:aws:bedrock:us-east-1:000000000000:model-invocation-job/abcdefghijkl");
        job.setRoleArn("arn:aws:iam::000000000000:role/batch");
        job.setOutputDataConfig(JacksonConfig.jsonMapper().readTree(
                "{\"s3OutputDataConfig\":{\"s3Uri\":\"s3://out-bucket/out/\"" + owner + "}}"));
        return job;
    }
}
