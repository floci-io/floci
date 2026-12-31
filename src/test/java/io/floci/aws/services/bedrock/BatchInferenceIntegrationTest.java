package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.ConflictException;
import software.amazon.awssdk.services.bedrock.model.CreateModelInvocationJobRequest;
import software.amazon.awssdk.services.bedrock.model.GetModelInvocationJobResponse;
import software.amazon.awssdk.services.bedrock.model.ListModelInvocationJobsResponse;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationJobStatus;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationJobSummary;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationType;
import software.amazon.awssdk.services.bedrock.model.ResourceNotFoundException;
import software.amazon.awssdk.services.bedrock.model.SortOrder;
import software.amazon.awssdk.services.bedrock.model.Tag;
import software.amazon.awssdk.services.bedrock.model.ValidationException;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Batch inference as the AWS SDK sees it, against the stub backend. */
@QuarkusTest
class BatchInferenceIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/batch";
    private static final String MODEL = "anthropic.claude-3-haiku-20240307-v1:0";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final String bucket = "batch-inference-" + UUID.randomUUID();
    @AutoClose
    private BedrockClient bedrock;
    @AutoClose
    private S3Client s3;

    @BeforeEach
    void setUp() {
        bedrock = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        s3.createBucket(r -> r.bucket(bucket));
    }

    @AfterEach
    void tearDown() {
        S3TestClients.deleteBucket(s3, bucket);
    }

    @Test
    void anInvokeModelJobAnswersEachFileBelowItsFolder() {
        put("in/one.jsonl", """
                {"recordId":"R1","modelInput":{"anthropic_version":"bedrock-2023-05-31","max_tokens":10,"messages":[]}}
                {"modelInput":{"max_tokens":10}}
                """);
        put("in/more/two.jsonl", "{\"recordId\":\"R3\",\"modelInput\":{}}");
        put("in/readme.txt", "not input");
        put("inside.jsonl", "not json, and not below the folder");
        String arn = create(r -> { });
        assertTrue(arn.matches("arn:aws:bedrock:us-east-1:000000000000:model-invocation-job/[a-z0-9]{12}"), arn);

        GetModelInvocationJobResponse job = awaitEnd(arn);

        assertEquals(ModelInvocationJobStatus.COMPLETED, job.status(), job.message());
        assertEquals(arn, job.jobArn());
        assertEquals("batch-job", job.jobName());
        assertEquals(MODEL, job.modelId());
        assertEquals(ROLE, job.roleArn());
        assertEquals(ModelInvocationType.INVOKE_MODEL, job.modelInvocationType());
        assertEquals("s3://" + bucket + "/in/", job.inputDataConfig().s3InputDataConfig().s3Uri());
        assertEquals("s3://" + bucket + "/out", job.outputDataConfig().s3OutputDataConfig().s3Uri());
        assertEquals(24, job.timeoutDurationInHours());
        assertEquals(job.submitTime().plus(Duration.ofHours(24)), job.jobExpirationTime());
        assertFalse(job.endTime().isBefore(job.submitTime()));
        assertEquals(List.of(3L, 3L, 3L, 0L), List.of(job.totalRecordCount(), job.processedRecordCount(),
                job.successRecordCount(), job.errorRecordCount()));

        String folder = "out/" + idOf(arn) + "/";
        assertEquals(List.of(folder + "manifest.json.out", folder + "more/two.jsonl.out", folder + "one.jsonl.out"),
                s3.listObjectsV2(r -> r.bucket(bucket).prefix("out/")).contents().stream().map(S3Object::key).toList());
        List<JsonNode> lines = lines(folder + "one.jsonl.out");
        assertEquals("R1", lines.get(0).path("recordId").asString());
        assertEquals(10, lines.get(0).path("modelInput").path("max_tokens").asInt());
        assertEquals("Floci stub response",
                lines.get(0).path("modelOutput").path("content").get(0).path("text").asString());
        assertFalse(lines.get(1).path("recordId").asString().isEmpty());
        JsonNode manifest = lines(folder + "manifest.json.out").getFirst();
        assertEquals(3, manifest.path("successRecordCount").asInt());
        assertEquals(30, manifest.path("inputTokenCount").asInt());
        assertEquals(36, manifest.path("outputTokenCount").asInt());
    }

    @Test
    void aConverseJobReportsTheRecordConverseRefuses() {
        put("in/c.jsonl", """
                {"recordId":"ok","modelInput":{"messages":[{"role":"user","content":[{"text":"hi"}]}]}}
                {"recordId":"bad","modelInput":{"messages":[]}}
                """);
        String arn = create(r -> r.modelInvocationType(ModelInvocationType.CONVERSE)
                .inputDataConfig(i -> i.s3InputDataConfig(s -> s.s3Uri("s3://" + bucket + "/in/c.jsonl"))));

        GetModelInvocationJobResponse job = awaitEnd(arn);

        assertEquals(ModelInvocationJobStatus.COMPLETED, job.status(), job.message());
        assertEquals(1, job.successRecordCount());
        assertEquals(1, job.errorRecordCount());
        List<JsonNode> lines = lines("out/" + idOf(arn) + "/c.jsonl.out");
        assertEquals("assistant", lines.get(0).path("modelOutput").path("output").path("message").path("role").asString());
        assertFalse(lines.get(1).has("modelOutput"));
        assertEquals(400, lines.get(1).path("error").path("errorCode").asInt());
        assertEquals("messages is required and must be a non-empty array.",
                lines.get(1).path("error").path("errorMessage").asString());
    }

    @Test
    void theOutputIsEncryptedUnderTheKeyTheJobNames() {
        put("in/x.jsonl", "{\"modelInput\":{}}");
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String key = kms.createKey().keyMetadata().arn();
            try {
                String arn = create(r -> r.outputDataConfig(o -> o.s3OutputDataConfig(
                        s -> s.s3Uri("s3://" + bucket + "/out/").s3EncryptionKeyId(key))));
                GetModelInvocationJobResponse job = awaitEnd(arn);
                assertEquals(ModelInvocationJobStatus.COMPLETED, job.status(), job.message());
                assertEquals(key, s3.headObject(r -> r.bucket(bucket).key("out/" + idOf(arn) + "/x.jsonl.out"))
                        .ssekmsKeyId());
            } finally {
                kms.scheduleKeyDeletion(r -> r.keyId(key).pendingWindowInDays(7));
            }
        }
    }

    @Test
    void aJobWithoutUsableInputFails() {
        GetModelInvocationJobResponse empty = awaitEnd(create(r -> { }));
        assertEquals(ModelInvocationJobStatus.FAILED, empty.status());
        assertTrue(empty.message().startsWith("No .jsonl files were found"), empty.message());

        GetModelInvocationJobResponse noObject = awaitEnd(create(r -> r.inputDataConfig(
                i -> i.s3InputDataConfig(s -> s.s3Uri("s3://" + bucket + "/none.jsonl")))));
        assertEquals(ModelInvocationJobStatus.FAILED, noObject.status());

        GetModelInvocationJobResponse noBucket = awaitEnd(create(r -> r.outputDataConfig(
                o -> o.s3OutputDataConfig(s -> s.s3Uri("s3://no-such-bucket-" + UUID.randomUUID())))));
        assertEquals(ModelInvocationJobStatus.FAILED, noBucket.status());
        assertTrue(noBucket.message().contains("does not exist"), noBucket.message());

        put("in/x.jsonl", "{}");
        GetModelInvocationJobResponse otherOwner = awaitEnd(create(r -> r.inputDataConfig(i -> i.s3InputDataConfig(
                s -> s.s3Uri("s3://" + bucket + "/in/").s3BucketOwner("111122223333")))));
        assertEquals(ModelInvocationJobStatus.FAILED, otherOwner.status());
        assertTrue(otherOwner.message().contains("does not belong"), otherOwner.message());
    }

    @Test
    void aJobIsFoundByItsIdOrItsArnInItsOwnRegionAndAccountOnly() {
        String arn = create(r -> { });
        assertEquals(arn, bedrock.getModelInvocationJob(r -> r.jobIdentifier(idOf(arn))).jobArn());
        assertEquals(ModelInvocationJobStatus.FAILED, awaitEnd(arn).status());
        assertThrows(ConflictException.class, () -> bedrock.stopModelInvocationJob(r -> r.jobIdentifier(arn)));

        try (BedrockClient elsewhere = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.EU_WEST_1);
             BedrockClient other = AwsTestClients.create(BedrockClient.builder(), "111122223333", Region.US_EAST_1)) {
            for (BedrockClient client : List.of(elsewhere, other)) {
                for (String identifier : List.of(arn, idOf(arn))) {
                    assertThrows(ResourceNotFoundException.class,
                            () -> client.getModelInvocationJob(r -> r.jobIdentifier(identifier)));
                    assertThrows(ResourceNotFoundException.class,
                            () -> client.stopModelInvocationJob(r -> r.jobIdentifier(identifier)));
                }
                assertTrue(client.listModelInvocationJobs(r -> r.maxResults(1000)).invocationJobSummaries().stream()
                        .noneMatch(job -> job.jobArn().equals(arn)));
            }
        }
        assertThrows(ValidationException.class, () -> bedrock.getModelInvocationJob(r -> r.jobIdentifier("Not-An-Id")));
    }

    @Test
    void aListingFiltersSortsAndPages() {
        String marker = "l" + UUID.randomUUID().toString().substring(0, 8);
        String first = create(r -> r.jobName(marker + "-one"));
        Instant firstSubmitted = awaitEnd(first).submitTime();
        String second = create(r -> r.jobName(marker + "-two"));
        Instant secondSubmitted = awaitEnd(second).submitTime();

        assertEquals(List.of(second, first), arns(bedrock.listModelInvocationJobs(r -> r.nameContains(marker))));
        assertEquals(List.of(first, second), arns(bedrock.listModelInvocationJobs(
                r -> r.nameContains(marker).sortBy("CreationTime").sortOrder(SortOrder.ASCENDING))));
        assertEquals(List.of(second, first), arns(bedrock.listModelInvocationJobs(
                r -> r.nameContains(marker).statusEquals(ModelInvocationJobStatus.FAILED))));
        assertEquals(List.of(), arns(bedrock.listModelInvocationJobs(
                r -> r.nameContains(marker).statusEquals(ModelInvocationJobStatus.COMPLETED))));
        assertEquals(List.of(second), arns(bedrock.listModelInvocationJobs(
                r -> r.nameContains(marker).submitTimeAfter(firstSubmitted))));
        assertEquals(List.of(first), arns(bedrock.listModelInvocationJobs(
                r -> r.nameContains(marker).submitTimeBefore(secondSubmitted))));

        ListModelInvocationJobsResponse page = bedrock.listModelInvocationJobs(r -> r.nameContains(marker).maxResults(1));
        assertEquals(List.of(second), arns(page));
        ListModelInvocationJobsResponse last = bedrock.listModelInvocationJobs(
                r -> r.nameContains(marker).maxResults(1).nextToken(page.nextToken()));
        assertEquals(List.of(first), arns(last));
        assertEquals(null, last.nextToken());
        assertThrows(ValidationException.class, () -> bedrock.listModelInvocationJobs(r -> r.maxResults(1001)));
        assertThrows(ValidationException.class, () -> bedrock.listModelInvocationJobs(r -> r.statusEquals("Done")));
    }

    @Test
    void aRepeatedClientRequestTokenNamesTheSameJob() {
        String token = UUID.randomUUID().toString();
        String arn = create(r -> r.clientRequestToken(token));
        assertEquals(arn, create(r -> r.clientRequestToken(token)));
        assertFalse(arn.equals(create(r -> r.clientRequestToken(UUID.randomUUID().toString()))));
        assertEquals(token, bedrock.getModelInvocationJob(r -> r.jobIdentifier(arn)).clientRequestToken());
    }

    @Test
    void aJobIsTaggedAsBedrocksOtherResourcesAre() {
        String arn = create(r -> r.tags(tag("team", "data")));
        bedrock.tagResource(r -> r.resourceARN(arn).tags(tag("env", "dev")));
        assertEquals(Set.of(tag("team", "data"), tag("env", "dev")), tags(arn));
        bedrock.untagResource(r -> r.resourceARN(arn).tagKeys("team"));
        assertEquals(Set.of(tag("env", "dev")), tags(arn));
        assertThrows(ResourceNotFoundException.class, () -> tags(arn.substring(0, arn.length() - 12) + "aaaaaaaaaaaa"));
    }

    @Test
    void aRequestTheModelRefusesStartsNoJob() {
        for (Consumer<CreateModelInvocationJobRequest.Builder> broken
                : List.<Consumer<CreateModelInvocationJobRequest.Builder>>of(
                        r -> r.jobName(null), r -> r.jobName("no spaces"), r -> r.roleArn("role"), r -> r.modelId(null),
                        r -> r.timeoutDurationInHours(1), r -> r.modelInvocationType("Batch"),
                        r -> r.inputDataConfig(i -> { }), r -> r.outputDataConfig(o -> { }),
                        r -> r.inputDataConfig(i -> i.s3InputDataConfig(s -> s.s3Uri("http://bucket/key"))))) {
            assertThrows(ValidationException.class, () -> create(broken));
        }
    }

    private String create(Consumer<CreateModelInvocationJobRequest.Builder> change) {
        return bedrock.createModelInvocationJob(r -> {
            r.jobName("batch-job").roleArn(ROLE).modelId(MODEL)
                    .inputDataConfig(i -> i.s3InputDataConfig(s -> s.s3Uri("s3://" + bucket + "/in/")))
                    .outputDataConfig(o -> o.s3OutputDataConfig(s -> s.s3Uri("s3://" + bucket + "/out")));
            change.accept(r);
        }).jobArn();
    }

    private GetModelInvocationJobResponse awaitEnd(String arn) {
        return await("Batch inference job " + arn)
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(20))
                .atMost(Duration.ofSeconds(30))
                .until(() -> bedrock.getModelInvocationJob(r -> r.jobIdentifier(arn)), job -> job.endTime() != null);
    }

    private void put(String key, String content) {
        s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromString(content));
    }

    private List<JsonNode> lines(String key) {
        return s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asUtf8String().lines().map(MAPPER::readTree).toList();
    }

    private Set<Tag> tags(String arn) {
        return Set.copyOf(bedrock.listTagsForResource(r -> r.resourceARN(arn)).tags());
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static String idOf(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }

    private static List<String> arns(ListModelInvocationJobsResponse response) {
        return response.invocationJobSummaries().stream().map(ModelInvocationJobSummary::jobArn).toList();
    }
}
