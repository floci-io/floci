package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.GetModelInvocationJobResponse;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationJobStatus;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationJobSummary;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationType;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Bedrock batch inference")
class BedrockBatchInferenceTest {

    private static final String BUCKET = TestFixtures.uniqueName("bedrock-batch");

    private static BedrockClient bedrock;
    private static S3Client s3;

    @BeforeAll
    static void setUp() {
        bedrock = TestFixtures.bedrockClient();
        s3 = TestFixtures.s3Client();
        s3.createBucket(r -> r.bucket(BUCKET));
    }

    @AfterAll
    static void tearDown() {
        TestFixtures.deleteBucketContents(s3, BUCKET);
        s3.deleteBucket(r -> r.bucket(BUCKET));
        s3.close();
        bedrock.close();
    }

    @Test
    @DisplayName("A job answers its records and writes its output and manifest to S3")
    void runsAJob() throws InterruptedException {
        s3.putObject(r -> r.bucket(BUCKET).key("in/records.jsonl"), RequestBody.fromString("""
                {"recordId":"R1","modelInput":{"messages":[{"role":"user","content":[{"text":"hi"}]}]}}
                {"recordId":"R2","modelInput":{"messages":[]}}
                """));
        String name = TestFixtures.uniqueName("job");
        String arn = bedrock.createModelInvocationJob(r -> r.jobName(name)
                .roleArn("arn:aws:iam::000000000000:role/batch")
                .modelId("anthropic.claude-3-haiku-20240307-v1:0")
                .modelInvocationType(ModelInvocationType.CONVERSE)
                .inputDataConfig(i -> i.s3InputDataConfig(s -> s.s3Uri("s3://" + BUCKET + "/in/")))
                .outputDataConfig(o -> o.s3OutputDataConfig(s -> s.s3Uri("s3://" + BUCKET + "/out/")))).jobArn();

        TestFixtures.await(() -> bedrock.getModelInvocationJob(r -> r.jobIdentifier(arn)).endTime() != null,
                "Batch inference job " + arn, "its end", Duration.ofSeconds(30).toNanos(), 100);
        GetModelInvocationJobResponse job = bedrock.getModelInvocationJob(r -> r.jobIdentifier(arn));

        assertThat(job.status()).as(job.message()).isEqualTo(ModelInvocationJobStatus.COMPLETED);
        assertThat(job.successRecordCount()).isEqualTo(1);
        assertThat(job.errorRecordCount()).isEqualTo(1);
        String folder = "out/" + arn.substring(arn.lastIndexOf('/') + 1) + "/";
        assertThat(s3.getObjectAsBytes(r -> r.bucket(BUCKET).key(folder + "records.jsonl.out")).asUtf8String())
                .contains("\"modelOutput\"").contains("\"errorCode\":400");
        assertThat(s3.getObjectAsBytes(r -> r.bucket(BUCKET).key(folder + "manifest.json.out")).asUtf8String())
                .contains("\"totalRecordCount\":2");
        assertThat(bedrock.listModelInvocationJobs(r -> r.nameContains(name)).invocationJobSummaries())
                .extracting(ModelInvocationJobSummary::jobArn).containsExactly(arn);
    }
}
