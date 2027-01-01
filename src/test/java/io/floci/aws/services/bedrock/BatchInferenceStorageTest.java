package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which buckets a batch inference job may use: any there is, unless it names the account the bucket belongs to. */
class BatchInferenceStorageTest {

    private static final String OTHER_ACCOUNT = "555566667777";

    private final S3Service s3 = mock(S3Service.class);
    private final BatchInferenceStorage storage = new BatchInferenceStorage(s3);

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

    private static ModelInvocationJob job(String owner) {
        ModelInvocationJob job = new ModelInvocationJob();
        job.setJobArn("arn:aws:bedrock:us-east-1:000000000000:model-invocation-job/abcdefghijkl");
        job.setOutputDataConfig(JacksonConfig.jsonMapper().readTree(
                "{\"s3OutputDataConfig\":{\"s3Uri\":\"s3://out-bucket/out/\"" + owner + "}}"));
        return job;
    }
}
