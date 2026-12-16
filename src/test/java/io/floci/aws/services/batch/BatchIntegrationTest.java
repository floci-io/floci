package io.floci.aws.services.batch;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.JobDetail;
import software.amazon.awssdk.services.batch.model.JobStatus;
import software.amazon.awssdk.services.batch.model.JobSummary;
import software.amazon.awssdk.services.batch.model.ListJobsRequest;
import software.amazon.awssdk.services.batch.model.ListJobsResponse;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class BatchIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/batch/aws4_request";
    private static final String EU_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/eu-west-1/batch/aws4_request";

    @Test
    void submitDescribeAndListImmediateJob() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-queue-" + suffix, createComputeEnvironment("batch-ce-" + suffix));
        String definitionArn = registerJobDefinition("batch-job-" + suffix,
                "[\"Ref::inputKey\",\"Ref::outputKey\",\"--literal\"]",
                "[{\"name\":\"MODE\",\"value\":\"definition\"}]");

        String jobId = givenJson("""
                {
                  "jobName": "batch-submit-%s",
                  "jobQueue": "%s",
                  "jobDefinition": "%s",
                  "parameters": {
                    "inputKey": "payloads/input.json",
                    "outputKey": "payloads/output.json"
                  },
                  "containerOverrides": {
                    "environment": [{"name":"MODE","value":"override"}]
                  },
                  "timeout": {"attemptDurationSeconds": 60}
                }
                """.formatted(suffix, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(200)
            .body("jobId", notNullValue())
            .body("jobArn", containsString(":batch:us-east-1:000000000000:job/"))
            .extract().path("jobId");

        givenJson("{\"jobs\":[\"%s\"]}".formatted(jobId))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs", hasSize(1))
            .body("jobs[0].status", equalTo("SUCCEEDED"))
            .body("jobs[0].jobQueue", equalTo(queueArn))
            .body("jobs[0].jobDefinition", equalTo(definitionArn))
            .body("jobs[0].container.command[0]", equalTo("payloads/input.json"))
            .body("jobs[0].container.command[1]", equalTo("payloads/output.json"))
            .body("jobs[0].container.command[2]", equalTo("--literal"))
            .body("jobs[0].container.environment.find { it.name == 'MODE' }.value", equalTo("override"))
            .body("jobs[0].attempts", hasSize(1))
            .body("jobs[0].attempts[0].container.exitCode", equalTo(0))
            .body("jobs[0].attempts[0].container.taskArn", nullValue());

        givenJson("{\"jobQueue\":\"%s\",\"jobStatus\":\"SUCCEEDED\"}".formatted(queueArn))
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(200)
            .body("jobSummaryList", hasSize(greaterThan(0)))
            .body("jobSummaryList.find { it.jobId == '%s' }.status".formatted(jobId), equalTo("SUCCEEDED"))
            .body("jobSummaryList.find { it.jobId == '%s' }.jobQueue".formatted(jobId), nullValue())
            .body("jobSummaryList.find { it.jobId == '%s' }.container.exitCode".formatted(jobId), equalTo(0))
            .body("jobSummaryList.find { it.jobId == '%s' }.container.logStreamName".formatted(jobId), nullValue())
            .body("jobSummaryList.find { it.jobId == '%s' }.container.taskArn".formatted(jobId), nullValue());
    }

    @Test
    void cancelAndTerminateJobExposeAwsRoutes() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-control-queue-" + suffix,
                createComputeEnvironment("batch-control-ce-" + suffix));
        String definitionArn = registerJobDefinition("batch-control-job-" + suffix, "[]", "[]");
        String jobId = submit(queueArn, definitionArn, "batch-control-submit-" + suffix);

        givenJson("""
                {"jobId":"%s","reason":"No longer needed"}
                """.formatted(jobId))
        .when()
            .post("/v1/canceljob")
        .then()
            .statusCode(200);

        givenJson("""
                {"jobId":"%s","reason":"Stop requested"}
                """.formatted(jobId))
        .when()
            .post("/v1/terminatejob")
        .then()
            .statusCode(200);

        givenJson("""
                {"jobId":"%s"}
                """.formatted(jobId))
        .when()
            .post("/v1/canceljob")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {"jobId":"missing-job","reason":"Stop requested"}
                """)
        .when()
            .post("/v1/terminatejob")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));
    }

    @Test
    void jobDefinitionRevisionsAndDeregister() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-rev-queue-" + suffix, createComputeEnvironment("batch-rev-ce-" + suffix));
        String jobName = "batch-rev-job-" + suffix;
        String revisionOne = registerJobDefinition(jobName, "[\"rev1\"]", "[]");
        String revisionTwo = registerJobDefinition(jobName, "[\"rev2\"]", "[]");

        givenJson("{\"jobDefinition\":\"%s\"}".formatted(jobName))
        .when()
            .post("/v1/deregisterjobdefinition")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("{\"jobDefinition\":\"%s\"}".formatted(revisionTwo))
        .when()
            .post("/v1/deregisterjobdefinition")
        .then()
            .statusCode(200);

        givenJson("{\"jobDefinitionName\":\"%s\",\"status\":\"ACTIVE\"}".formatted(jobName))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions", hasSize(1))
            .body("jobDefinitions[0].jobDefinitionArn", equalTo(revisionOne))
            .body("jobDefinitions[0].revision", equalTo(1));

        String jobId = givenJson("""
                {"jobName":"latest-active-%s","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(suffix, queueArn, jobName))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(200)
            .extract().path("jobId");

        givenJson("{\"jobs\":[\"%s\"]}".formatted(jobId))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs[0].jobDefinition", equalTo(revisionOne))
            .body("jobs[0].container.command[0]", equalTo("rev1"));
    }

    @Test
    void submitResolvesJobDefinitionNameRevisionAndArns() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-resolve-queue-" + suffix, createComputeEnvironment("batch-resolve-ce-" + suffix));
        String jobName = "batch-resolve-job-" + suffix;
        String revisionOne = registerJobDefinition(jobName, "[\"rev1\"]", "[]");
        String revisionTwo = registerJobDefinition(jobName, "[\"rev2\"]", "[]");
        String arnWithoutRevision = revisionTwo.substring(0, revisionTwo.lastIndexOf(':'));

        String byNameRevision = submit(queueArn, jobName + ":1", "batch-resolve-name-rev-" + suffix);
        String byFullArn = submit(queueArn, revisionTwo, "batch-resolve-full-arn-" + suffix);
        String byArnWithoutRevision = submit(queueArn, arnWithoutRevision, "batch-resolve-arn-latest-" + suffix);

        givenJson("{\"jobs\":[\"%s\",\"%s\",\"%s\"]}".formatted(byNameRevision, byFullArn, byArnWithoutRevision))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs.find { it.jobId == '%s' }.jobDefinition".formatted(byNameRevision), equalTo(revisionOne))
            .body("jobs.find { it.jobId == '%s' }.container.command[0]".formatted(byNameRevision), equalTo("rev1"))
            .body("jobs.find { it.jobId == '%s' }.jobDefinition".formatted(byFullArn), equalTo(revisionTwo))
            .body("jobs.find { it.jobId == '%s' }.container.command[0]".formatted(byFullArn), equalTo("rev2"))
            .body("jobs.find { it.jobId == '%s' }.jobDefinition".formatted(byArnWithoutRevision), equalTo(revisionTwo))
            .body("jobs.find { it.jobId == '%s' }.container.command[0]".formatted(byArnWithoutRevision), equalTo("rev2"));
    }

    @Test
    void listJobsPaginatesNewestFirst() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-page-queue-" + suffix, createComputeEnvironment("batch-page-ce-" + suffix));
        String definitionArn = registerJobDefinition("batch-page-job-" + suffix, "[\"ok\"]", "[]");
        String firstId = submit(queueArn, definitionArn, "batch-page-first-" + suffix);
        String secondId = submit(queueArn, definitionArn, "batch-page-second-" + suffix);

        try (BatchClient batch = AwsTestClients.create(BatchClient.builder(), "test", Region.US_EAST_1)) {
            ListJobsRequest request = ListJobsRequest.builder()
                    .jobQueue(queueArn).jobStatus(JobStatus.SUCCEEDED).maxResults(1).build();
            ListJobsResponse firstPage = batch.listJobs(request);
            assertEquals(1, firstPage.jobSummaryList().size());
            assertNotNull(firstPage.nextToken());

            ListJobsResponse lastPage = batch.listJobs(request.toBuilder().nextToken(firstPage.nextToken()).build());
            assertEquals(1, lastPage.jobSummaryList().size());
            assertNull(lastPage.nextToken());

            JobSummary first = firstPage.jobSummaryList().getFirst();
            JobSummary last = lastPage.jobSummaryList().getFirst();
            assertThat(List.of(first.jobId(), last.jobId()), containsInAnyOrder(firstId, secondId));
            Map<String, Long> createdAt = batch.describeJobs(r -> r.jobs(firstId, secondId)).jobs().stream()
                    .collect(Collectors.toMap(JobDetail::jobId, JobDetail::createdAt));
            assertEquals(createdAt.get(first.jobId()), first.createdAt());
            assertEquals(createdAt.get(last.jobId()), last.createdAt());
            assertTrue(first.createdAt() >= last.createdAt(), "Pages must be in descending creation order");
        }
    }

    @Test
    void listJobsUsesAwsFilters() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-dedupe-queue-" + suffix, createComputeEnvironment("batch-dedupe-ce-" + suffix));
        String definitionArn = registerJobDefinition("batch-dedupe-job-" + suffix, "[\"ok\"]", "[]");
        String prefix = "batch-dedupe-match-" + suffix;
        String oldName = prefix + "-old";
        String newName = prefix + "-new";

        String oldId = submit(queueArn, definitionArn, oldName);
        String newId = submit(queueArn, definitionArn, newName);
        String otherId = submit(queueArn, definitionArn, "batch-dedupe-other-" + suffix);

        givenJson("""
                {
                  "jobQueue":"%s",
                  "jobStatus":"RUNNING",
                  "filters":[{"name":"JOB_NAME","values":["%s*"]}]
                }
                """.formatted(queueArn, prefix.toUpperCase()))
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(200)
            .body("jobSummaryList", hasSize(2))
            .body("jobSummaryList.find { it.jobName == '%s' }.jobId".formatted(oldName), notNullValue())
            .body("jobSummaryList.find { it.jobName == '%s' }.jobId".formatted(newName), notNullValue());

        try (BatchClient batch = AwsTestClients.create(BatchClient.builder(), "test", Region.US_EAST_1)) {
            List<JobDetail> jobs = batch.describeJobs(r -> r.jobs(oldId, newId, otherId)).jobs();
            assertThat(jobs.stream().map(JobDetail::jobId).toList(), containsInAnyOrder(oldId, newId, otherId));
            List<Long> creationTimes = jobs.stream().map(JobDetail::createdAt).toList();
            long earliest = Collections.min(creationTimes);
            assertThat(jobsCreatedAfter(batch, queueArn, earliest - 1), containsInAnyOrder(oldId, newId, otherId));

            long cutoff = firstUnusedTimestampAfter(earliest, creationTimes);
            List<String> laterIds = jobs.stream().filter(job -> job.createdAt() > cutoff)
                    .map(JobDetail::jobId).sorted().toList();
            assertEquals(laterIds, jobsCreatedAfter(batch, queueArn, cutoff).stream().sorted().toList());
        }

        givenJson("""
                {
                  "jobQueue":"%s",
                  "filters":[
                    {"name":"JOB_NAME","values":["%s*"]},
                    {"name":"AFTER_CREATED_AT","values":["0"]}
                  ]
                }
                """.formatted(queueArn, prefix))
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));
    }

    private static long firstUnusedTimestampAfter(long timestamp, List<Long> creationTimes) {
        long cutoff = timestamp + 1;
        while (creationTimes.contains(cutoff)) {
            cutoff++;
        }
        return cutoff;
    }

    private List<String> jobsCreatedAfter(BatchClient batch, String queueArn, long cutoff) {
        ListJobsResponse result = batch.listJobs(r -> r.jobQueue(queueArn).jobStatus(JobStatus.SUCCEEDED)
                .filters(f -> f.name("AFTER_CREATED_AT").values(Long.toString(cutoff))));
        return result.jobSummaryList().stream().map(JobSummary::jobId).toList();
    }

    @Test
    void describeControlPlaneResourcesPaginateAndValidateJobDefinitionFilters() {
        String suffix = uniqueSuffix();
        String firstCompute = createComputeEnvironment("batch-desc-ce-a-" + suffix);
        String secondCompute = createComputeEnvironment("batch-desc-ce-b-" + suffix);
        createQueue("batch-desc-queue-a-" + suffix, firstCompute);
        createQueue("batch-desc-queue-b-" + suffix, secondCompute);
        String definitionOne = registerJobDefinition("batch-desc-job-a-" + suffix, "[\"a\"]", "[]");
        String definitionTwo = registerJobDefinition("batch-desc-job-b-" + suffix, "[\"b\"]", "[]");

        givenJson("{\"computeEnvironments\":[\"%s\",\"%s\"],\"maxResults\":1}".formatted(firstCompute, secondCompute))
        .when()
            .post("/v1/describecomputeenvironments")
        .then()
            .statusCode(200)
            .body("computeEnvironments", hasSize(1))
            .body("computeEnvironments[0].createdAt", nullValue())
            .body("computeEnvironments[0].region", nullValue())
            .body("computeEnvironments[0].accountId", nullValue())
            .body("nextToken", equalTo("1"));

        givenJson("{\"jobQueues\":[\"batch-desc-queue-a-%s\"],\"maxResults\":1}".formatted(suffix))
        .when()
            .post("/v1/describejobqueues")
        .then()
            .statusCode(200)
            .body("jobQueues", hasSize(1))
            .body("jobQueues[0].createdAt", nullValue())
            .body("jobQueues[0].region", nullValue())
            .body("jobQueues[0].accountId", nullValue());

        givenJson("""
                {"jobDefinitions":["%s","%s"],"maxResults":1}
                """.formatted(definitionOne, definitionTwo))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions", hasSize(1))
            .body("jobDefinitions[0].createdAt", nullValue())
            .body("jobDefinitions[0].region", nullValue())
            .body("jobDefinitions[0].accountId", nullValue())
            .body("jobDefinitions[0].containerProperties.jobRoleArn", nullValue())
            .body("jobDefinitions[0].retryStrategy.evaluateOnExit", nullValue())
            .body("nextToken", equalTo("1"));

        givenJson("""
                {"jobDefinitions":["%s"],"status":"ACTIVE"}
                """.formatted(definitionOne))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));
    }

    @Test
    void validationErrorsUseClientException() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-error-queue-" + suffix, createComputeEnvironment("batch-error-ce-" + suffix));
        String definitionArn = registerJobDefinition("batch-error-job-" + suffix, "[\"ok\"]", "[]");

        givenJson("{}")
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {"jobName":"missing-queue-%s","jobQueue":"missing","jobDefinition":"%s"}
                """.formatted(suffix, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "jobName":"bad-env-%s",
                  "jobQueue":"%s",
                  "jobDefinition":"%s",
                  "containerOverrides": {
                    "environment": [{"name":"AWS_BATCH_BAD","value":"nope"}]
                  }
                }
                """.formatted(suffix, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "jobDefinitionName": "bad-retry-%s",
                  "type": "container",
                  "containerProperties": {"image":"public.ecr.aws/example/job:latest"},
                  "retryStrategy": {"attempts": 11}
                }
                """.formatted(suffix))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "jobDefinitionName": "bad-timeout-%s",
                  "type": "container",
                  "containerProperties": {"image":"public.ecr.aws/example/job:latest"},
                  "timeout": {"attemptDurationSeconds": 59}
                }
                """.formatted(suffix))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "jobDefinitionName": "bad-type-%s",
                  "type": "multinode"
                }
                """.formatted(suffix))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "computeEnvironmentName": "bad-ce-missing-type-%s"
                }
                """.formatted(suffix))
        .when()
            .post("/v1/createcomputeenvironment")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "jobDefinitionName": "bad-missing-container-%s",
                  "type": "container"
                }
                """.formatted(suffix))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "jobDefinitionName": "bad-register-env-%s",
                  "type": "container",
                  "containerProperties": {
                    "environment": [{"name":"AWS_BATCH_BAD","value":"nope"}]
                  }
                }
                """.formatted(suffix))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {"jobName":"bad/name-%s","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(suffix, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("{\"jobDefinition\":\"batch-error-job-%s\"}".formatted(suffix))
        .when()
            .post("/v1/deregisterjobdefinition")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("{\"jobDefinitions\":[\"%s\"],\"nextToken\":\"not-a-number\"}".formatted(definitionArn))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));
    }

    @Test
    void listJobsInvalidMaxResultsCarriesBatchErrorEnvelopeAndRequestId() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-error-envelope-queue-" + suffix,
                createComputeEnvironment("batch-error-envelope-ce-" + suffix));
        List<Executable> checks = new ArrayList<>();

        for (String selector : List.of("jobQueue", "arrayJobId", "multiNodeJobId")) {
            String value = "jobQueue".equals(selector) ? queueArn : "missing-job";
            for (long maxResults : List.of(0L, -1L, -2147483649L, 4294967297L)) {
                checks.add(() -> {
                    Response response = givenJson("{\"%s\":\"%s\",\"maxResults\":%d}"
                            .formatted(selector, value, maxResults))
                    .when()
                        .post("/v1/listjobs");
                    assertBatchClientReason(response);
                });
            }
        }
        assertAll(checks);
    }

    @Test
    void listJobsMissingSelectorUsesBatchQueueReason() {
        Response response = givenJson("{}")
        .when()
            .post("/v1/listjobs");
        assertEquals("Job queue name is required.", assertBatchClientReason(response));
    }

    @Test
    void listJobsArrayAndMultiNodeSelectorsUseSpecificReason() {
        Response response = givenJson("{\"arrayJobId\":\"array-id\",\"multiNodeJobId\":\"node-id\"}")
        .when()
            .post("/v1/listjobs");
        assertEquals("Array job id and multinode job id cannot both be set.", assertBatchClientReason(response));
    }

    @Test
    void listJobsQueueAndAnotherSelectorKeepExclusiveReason() {
        for (String otherSelector : List.of("arrayJobId", "multiNodeJobId")) {
            Response response = givenJson("{\"jobQueue\":\"queue\",\"%s\":\"job-id\"}"
                    .formatted(otherSelector))
            .when()
                .post("/v1/listjobs");
            assertEquals("Exactly one of jobQueue, arrayJobId, or multiNodeJobId is required",
                    assertBatchClientReason(response));
        }
    }

    @Test
    void listJobsMalformedJsonUsesBatchErrorEnvelopeAndRequestId() {
        Response response = givenJson("{\"jobQueue\":")
        .when()
            .post("/v1/listjobs");
        assertEquals("Malformed JSON request body.", assertBatchClientReason(response));
    }

    @Test
    void describeJobsTooManyIdsUsesBatchErrorEnvelopeAndRequestId() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            ids.add("\"missing-job-" + i + "\"");
        }
        Response response = givenJson("{\"jobs\":[%s]}".formatted(String.join(",", ids)))
        .when()
            .post("/v1/describejobs");
        assertEquals("Maximum number of jobs supported is  100 .", assertBatchClientReason(response));
    }

    @Test
    void describeJobsMalformedJsonUsesBatchErrorEnvelopeAndRequestId() {
        Response response = givenJson("{\"jobs\":")
        .when()
            .post("/v1/describejobs");
        assertEquals("Malformed JSON request body.", assertBatchClientReason(response));
    }

    @Test
    void otherBatchMalformedJsonKeepsUnwrappedError() {
        Response response = givenJson("{\"jobQueues\":")
        .when()
            .post("/v1/describejobqueues");
        response.then().statusCode(400)
                .body("__type", equalTo("ClientException"))
                .body("message", equalTo("Malformed JSON request body."));
    }

    @Test
    void updateAndDeleteJobQueueSupportsTeardownFlow() {
        String suffix = uniqueSuffix();
        String queueName = "teardown-queue-" + suffix;
        String queueArn = createQueue(queueName, createComputeEnvironment("teardown-ce-" + suffix));

        givenJson("{\"jobQueue\":\"%s\"}".formatted(queueName))
        .when()
            .post("/v1/deletejobqueue")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("{\"jobQueue\":\"%s\",\"state\":\"DISABLED\",\"priority\":9}".formatted(queueName))
        .when()
            .post("/v1/updatejobqueue")
        .then()
            .statusCode(200)
            .body("jobQueueName", equalTo(queueName))
            .body("jobQueueArn", equalTo(queueArn));

        givenJson("{\"jobQueues\":[\"%s\"]}".formatted(queueArn))
        .when()
            .post("/v1/describejobqueues")
        .then()
            .statusCode(200)
            .body("jobQueues", hasSize(1))
            .body("jobQueues[0].state", equalTo("DISABLED"))
            .body("jobQueues[0].priority", equalTo(9));

        givenJson("{\"jobQueue\":\"%s\"}".formatted(queueName))
        .when()
            .post("/v1/deletejobqueue")
        .then()
            .statusCode(200)
            .body("isEmpty()", equalTo(true));

        givenJson("{\"jobQueues\":[\"%s\"]}".formatted(queueArn))
        .when()
            .post("/v1/describejobqueues")
        .then()
            .statusCode(200)
            .body("jobQueues", hasSize(0));

        givenJson("{\"jobQueue\":\"%s\"}".formatted(queueName))
        .when()
            .post("/v1/deletejobqueue")
        .then()
            .statusCode(200);
    }

    @Test
    void updateAndDeleteComputeEnvironmentSupportsTeardownFlow() {
        String suffix = uniqueSuffix();
        String ceName = "teardown-ce-" + suffix;
        String ceArn = createComputeEnvironment(ceName);
        String queueName = "teardown-ce-queue-" + suffix;
        createQueue(queueName, ceArn);

        // AWS Batch requires DISABLED before delete: rejected while ENABLED.
        givenJson("{\"computeEnvironment\":\"%s\"}".formatted(ceName))
        .when()
            .post("/v1/deletecomputeenvironment")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("""
                {
                  "computeEnvironment": "%s",
                  "state": "DISABLED",
                  "serviceRole": "arn:aws:iam::000000000000:role/BatchServiceRole",
                  "computeResources": {"desiredvCpus": 0}
                }
                """.formatted(ceName))
        .when()
            .post("/v1/updatecomputeenvironment")
        .then()
            .statusCode(200)
            .body("computeEnvironmentName", equalTo(ceName))
            .body("computeEnvironmentArn", equalTo(ceArn));

        givenJson("{\"computeEnvironments\":[\"%s\"]}".formatted(ceArn))
        .when()
            .post("/v1/describecomputeenvironments")
        .then()
            .statusCode(200)
            .body("computeEnvironments", hasSize(1))
            .body("computeEnvironments[0].state", equalTo("DISABLED"))
            .body("computeEnvironments[0].serviceRole",
                    equalTo("arn:aws:iam::000000000000:role/BatchServiceRole"));

        // DISABLED but still referenced by a job queue's computeEnvironmentOrder: still rejected.
        givenJson("{\"computeEnvironment\":\"%s\"}".formatted(ceName))
        .when()
            .post("/v1/deletecomputeenvironment")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));

        givenJson("{\"jobQueue\":\"%s\",\"state\":\"DISABLED\"}".formatted(queueName))
        .when()
            .post("/v1/updatejobqueue")
        .then()
            .statusCode(200);
        givenJson("{\"jobQueue\":\"%s\"}".formatted(queueName))
        .when()
            .post("/v1/deletejobqueue")
        .then()
            .statusCode(200);

        givenJson("{\"computeEnvironment\":\"%s\"}".formatted(ceName))
        .when()
            .post("/v1/deletecomputeenvironment")
        .then()
            .statusCode(200)
            .body("isEmpty()", equalTo(true));

        givenJson("{\"computeEnvironments\":[\"%s\"]}".formatted(ceArn))
        .when()
            .post("/v1/describecomputeenvironments")
        .then()
            .statusCode(200)
            .body("computeEnvironments", hasSize(0));

        givenJson("{\"computeEnvironment\":\"%s\"}".formatted(ceName))
        .when()
            .post("/v1/deletecomputeenvironment")
        .then()
            .statusCode(200);
    }

    @Test
    void submitArrayJobOverTheWireFansOutAndAggregates() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-array-queue-" + suffix, createComputeEnvironment("batch-array-ce-" + suffix));
        String definitionArn = registerJobDefinition("batch-array-job-" + suffix, "[\"ok\"]", "[]");

        String parentId = givenJson("""
                {
                  "jobName": "batch-array-submit-%s",
                  "jobQueue": "%s",
                  "jobDefinition": "%s",
                  "arrayProperties": {"size": 3}
                }
                """.formatted(suffix, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(200)
            .body("jobId", notNullValue())
            .extract().path("jobId");

        givenJson("{\"jobs\":[\"%s\"]}".formatted(parentId))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs[0].status", equalTo("SUCCEEDED"))
            .body("jobs[0].arrayProperties.size", equalTo(3))
            .body("jobs[0].arrayProperties.statusSummary.SUCCEEDED", equalTo(3));

        givenJson("{\"jobs\":[\"%s:0\",\"%s:1\",\"%s:2\"]}".formatted(parentId, parentId, parentId))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs", hasSize(3))
            .body("jobs[0].arrayProperties.index", equalTo(0))
            .body("jobs[0].status", equalTo("SUCCEEDED"));

        givenJson("{\"arrayJobId\":\"%s\"}".formatted(parentId))
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(200)
            .body("jobSummaryList", hasSize(3));

        givenJson("{\"jobQueue\":\"%s\",\"jobStatus\":\"SUCCEEDED\"}".formatted(queueArn))
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(200)
            .body("jobSummaryList.findAll { it.jobId.startsWith('%s') }".formatted(parentId), hasSize(1));
    }

    @Test
    void submitArrayJobRejectsSizeOutOfRange() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-array-bad-queue-" + suffix, createComputeEnvironment("batch-array-bad-ce-" + suffix));
        String definitionArn = registerJobDefinition("batch-array-bad-job-" + suffix, "[\"ok\"]", "[]");

        givenJson("""
                {"jobName":"array-too-small-%s","jobQueue":"%s","jobDefinition":"%s","arrayProperties":{"size":1}}
                """.formatted(suffix, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ClientException"));
    }

    @Test
    void submitMultiNodeJobOverTheWireRunsAllNodes() {
        String suffix = uniqueSuffix();
        String queueArn = createQueue("batch-mnp-queue-" + suffix, createComputeEnvironment("batch-mnp-ce-" + suffix));
        String definitionArn = givenJson("""
                {
                  "jobDefinitionName": "batch-mnp-job-%s",
                  "type": "multinode",
                  "nodeProperties": {
                    "numNodes": 2,
                    "mainNode": 0,
                    "nodeRangeProperties": [
                      {"targetNodes": "0:0", "container": {"image": "public.ecr.aws/example/main:latest"}},
                      {"targetNodes": "1:1", "container": {"image": "public.ecr.aws/example/worker:latest"}}
                    ]
                  }
                }
                """.formatted(suffix))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(200)
            .extract().path("jobDefinitionArn");

        String jobId = givenJson("""
                {"jobName":"batch-mnp-submit-%s","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(suffix, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(200)
            .extract().path("jobId");

        givenJson("{\"jobs\":[\"%s\"]}".formatted(jobId))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs[0].status", equalTo("SUCCEEDED"))
            .body("jobs[0].nodeProperties.numNodes", equalTo(2))
            .body("jobs[0].nodeProperties.mainNode", equalTo(0))
            .body("jobs[0].container", nullValue());

        givenJson("{\"multiNodeJobId\":\"%s\"}".formatted(jobId))
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(200)
            .body("jobSummaryList", hasSize(2))
            .body("jobSummaryList.find { it.nodeProperties.nodeIndex == 0 }.nodeProperties.isMainNode", equalTo(true))
            .body("jobSummaryList.find { it.nodeProperties.nodeIndex == 1 }.nodeProperties.isMainNode", equalTo(false));
    }

    @Test
    void describeUnknownJobsReturnsEmptyList() {
        givenJson("{\"jobs\":[\"does-not-exist\"]}")
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs", hasSize(0));
    }

    @Test
    void tagRoutesTagListAndUntagAResource() {
        String suffix = uniqueSuffix();
        String computeArn = createComputeEnvironment("batch-tags-ce-" + suffix);
        // AWS serves Batch's tagging on /v1/tags/{resourceArn}, the ARN's slash encoded as an SDK sends it: one sent
        // unencoded is no route of Batch's.
        given()
            .header("Authorization", AUTH)
        .when()
            .get("/v1/tags/" + computeArn)
        .then()
            .statusCode(400)
            .body("message", equalTo("Invalid resource ARN: " + computeArn));

        givenJson("{\"tags\":{\"team\":\"a\",\"tier\":\"gold\"}}")
            .urlEncodingEnabled(false)
        .when()
            .post(tagsPath(computeArn))
        .then()
            .statusCode(200);
        givenJson("{\"tags\":{\"env\":\"blue\"}}")
            .urlEncodingEnabled(false)
        .when()
            .post(tagsPath(computeArn))
        .then()
            .statusCode(200);

        given()
            .header("Authorization", AUTH)
            .urlEncodingEnabled(false)
        .when()
            .get(tagsPath(computeArn))
        .then()
            .statusCode(200)
            .body("tags.team", equalTo("a"))
            .body("tags.tier", equalTo("gold"))
            .body("tags.env", equalTo("blue"));

        given()
            .header("Authorization", AUTH)
            .queryParam("tagKeys", "tier", "env")
            .urlEncodingEnabled(false)
        .when()
            .delete(tagsPath(computeArn))
        .then()
            .statusCode(200);

        given()
            .header("Authorization", AUTH)
            .urlEncodingEnabled(false)
        .when()
            .get(tagsPath(computeArn))
        .then()
            .statusCode(200)
            .body("tags.team", equalTo("a"))
            .body("tags.size()", equalTo(1));

        given()
            .header("Authorization", AUTH)
            .urlEncodingEnabled(false)
        .when()
            .get(tagsPath("arn:aws:batch:us-east-1:000000000000:job-queue/never-" + suffix))
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", "ClientException");
    }

    @Test
    void resourcesOfOneRegionAreInvisibleFromAnother() {
        String suffix = uniqueSuffix();
        String ceName = "batch-region-ce-" + suffix;
        String queueName = "batch-region-queue-" + suffix;
        String definitionName = "batch-region-job-" + suffix;
        String ceArn = createComputeEnvironment(ceName);
        String queueArn = createQueue(queueName, ceArn);
        String definitionArn = registerJobDefinition(definitionName, "[]", "[]");
        String jobId = submit(queueArn, definitionArn, "batch-region-submit-" + suffix);

        givenJson(EU_AUTH, "{}")
        .when()
            .post("/v1/describecomputeenvironments")
        .then()
            .statusCode(200)
            .body("computeEnvironments.computeEnvironmentArn", not(hasItem(ceArn)));
        givenJson(EU_AUTH, "{\"computeEnvironments\":[\"%s\",\"%s\"]}".formatted(ceName, ceArn))
        .when()
            .post("/v1/describecomputeenvironments")
        .then()
            .statusCode(200)
            .body("computeEnvironments", hasSize(0));
        givenJson(EU_AUTH, "{}")
        .when()
            .post("/v1/describejobqueues")
        .then()
            .statusCode(200)
            .body("jobQueues.jobQueueArn", not(hasItem(queueArn)));
        givenJson(EU_AUTH, "{\"jobQueues\":[\"%s\",\"%s\"]}".formatted(queueName, queueArn))
        .when()
            .post("/v1/describejobqueues")
        .then()
            .statusCode(200)
            .body("jobQueues", hasSize(0));
        givenJson(EU_AUTH, "{}")
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions.jobDefinitionArn", not(hasItem(definitionArn)));
        givenJson(EU_AUTH, "{\"jobDefinitions\":[\"%s\"]}".formatted(definitionArn))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions", hasSize(0));
        givenJson(EU_AUTH, "{\"jobs\":[\"%s\"]}".formatted(jobId))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs", hasSize(0));
        givenJson(EU_AUTH, "{\"jobId\":\"%s\",\"reason\":\"other region\"}".formatted(jobId))
        .when()
            .post("/v1/terminatejob")
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", "ClientException");
        givenJson(EU_AUTH, "{\"jobQueue\":\"%s\"}".formatted(queueName))
        .when()
            .post("/v1/listjobs")
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", "ClientException");
        givenJson(EU_AUTH, """
                {"jobName":"batch-region-eu-%s","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(suffix, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", "ClientException");
        given()
            .header("Authorization", EU_AUTH)
            .urlEncodingEnabled(false)
        .when()
            .get(tagsPath(ceArn))
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", "ClientException");

        String euCeArn = givenJson(EU_AUTH, """
                {"computeEnvironmentName":"%s","type":"MANAGED",
                 "computeResources":{"type":"FARGATE","maxvCpus":4}}
                """.formatted(ceName))
        .when()
            .post("/v1/createcomputeenvironment")
        .then()
            .statusCode(200)
            .body("computeEnvironmentArn", containsString(":batch:eu-west-1:"))
            .extract().path("computeEnvironmentArn");
        givenJson(EU_AUTH, """
                {"jobDefinitionName":"%s","type":"container","platformCapabilities":["FARGATE"],
                 "containerProperties":{"image":"public.ecr.aws/example/job:latest","command":[],
                  "resourceRequirements":[{"type":"VCPU","value":"1"},{"type":"MEMORY","value":"512"}]}}
                """.formatted(definitionName))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(200)
            .body("revision", equalTo(1));
        String secondRevisionArn = registerJobDefinition(definitionName, "[]", "[]");
        givenJson("{\"jobDefinitions\":[\"%s\"]}".formatted(secondRevisionArn))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions[0].revision", equalTo(2));

        givenJson("{\"computeEnvironments\":[\"%s\"]}".formatted(ceName))
        .when()
            .post("/v1/describecomputeenvironments")
        .then()
            .statusCode(200)
            .body("computeEnvironments", hasSize(1))
            .body("computeEnvironments[0].computeEnvironmentArn", equalTo(ceArn));
        givenJson("{\"jobs\":[\"%s\"]}".formatted(jobId))
        .when()
            .post("/v1/describejobs")
        .then()
            .statusCode(200)
            .body("jobs", hasSize(1));

        deregister(AUTH, definitionName + ":1");
        deregister(AUTH, definitionName + ":2");
        deregister(EU_AUTH, definitionName + ":1");
        deleteQueue(AUTH, queueArn);
        deleteComputeEnvironment(AUTH, ceArn);
        deleteComputeEnvironment(EU_AUTH, euCeArn);
    }

    @Test
    void aJobDefinitionArnOfAnotherRegionNeverReachesTheLocalRevision() {
        String definitionName = "batch-region-arn-" + uniqueSuffix();
        String usArn = registerJobDefinition(definitionName, "[]", "[]");
        String euArn = givenJson(EU_AUTH, """
                {"jobDefinitionName":"%s","type":"container","platformCapabilities":["FARGATE"],
                 "containerProperties":{"image":"public.ecr.aws/example/job:latest","command":[],
                  "resourceRequirements":[{"type":"VCPU","value":"1"},{"type":"MEMORY","value":"512"}]}}
                """.formatted(definitionName))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(200)
            .body("revision", equalTo(1))
            .extract().path("jobDefinitionArn");

        givenJson(EU_AUTH, "{\"jobDefinitions\":[\"%s\"]}".formatted(usArn))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions", hasSize(0));
        given()
            .header("Authorization", EU_AUTH)
            .urlEncodingEnabled(false)
        .when()
            .get(tagsPath(usArn))
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", "ClientException");
        givenJson(EU_AUTH, "{\"jobDefinition\":\"%s\"}".formatted(usArn))
        .when()
            .post("/v1/deregisterjobdefinition")
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", "ClientException");
        givenJson(EU_AUTH, "{\"jobDefinitions\":[\"%s\"]}".formatted(euArn))
        .when()
            .post("/v1/describejobdefinitions")
        .then()
            .statusCode(200)
            .body("jobDefinitions[0].status", equalTo("ACTIVE"));

        deregister(AUTH, definitionName + ":1");
        deregister(EU_AUTH, definitionName + ":1");
    }

    private static void deregister(String auth, String definition) {
        givenJson(auth, "{\"jobDefinition\":\"%s\"}".formatted(definition))
        .when()
            .post("/v1/deregisterjobdefinition")
        .then()
            .statusCode(200);
    }

    private static void deleteQueue(String auth, String queueArn) {
        givenJson(auth, "{\"jobQueue\":\"%s\",\"state\":\"DISABLED\"}".formatted(queueArn))
        .when()
            .post("/v1/updatejobqueue")
        .then()
            .statusCode(200);
        givenJson(auth, "{\"jobQueue\":\"%s\"}".formatted(queueArn))
        .when()
            .post("/v1/deletejobqueue")
        .then()
            .statusCode(200);
    }

    private static void deleteComputeEnvironment(String auth, String ceArn) {
        givenJson(auth, "{\"computeEnvironment\":\"%s\",\"state\":\"DISABLED\"}".formatted(ceArn))
        .when()
            .post("/v1/updatecomputeenvironment")
        .then()
            .statusCode(200);
        givenJson(auth, "{\"computeEnvironment\":\"%s\"}".formatted(ceArn))
        .when()
            .post("/v1/deletecomputeenvironment")
        .then()
            .statusCode(200);
    }

    /** The tag route of a resource, its ARN encoded as an SDK sends it. */
    private static String tagsPath(String arn) {
        return "/v1/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }

    private static String assertBatchClientReason(Response response) {
        response.then().statusCode(400)
                .body("__type", equalTo("ClientException"));
        String requestId = response.header("x-amzn-RequestId");
        assertTrue(requestId != null && !requestId.isBlank());
        assertEquals(requestId, response.header("x-amz-request-id"));
        String message = response.jsonPath().getString("message");
        String prefix = "Error executing request, Exception : ";
        String suffix = ", RequestId: " + requestId;
        assertTrue(message != null && message.startsWith(prefix) && message.endsWith(suffix), message);
        assertTrue(message.length() > prefix.length() + suffix.length(), message);
        return message.substring(prefix.length(), message.length() - suffix.length());
    }

    private static RequestSpecification givenJson(String body) {
        return givenJson(AUTH, body);
    }

    private static RequestSpecification givenJson(String auth, String body) {
        return given()
                .header("Authorization", auth)
                .contentType("application/json")
                .body(body);
    }

    private String createComputeEnvironment(String name) {
        return givenJson("""
                {
                  "computeEnvironmentName": "%s",
                  "type": "MANAGED",
                  "computeResources": {"type":"FARGATE","maxvCpus":4}
                }
                """.formatted(name))
        .when()
            .post("/v1/createcomputeenvironment")
        .then()
            .statusCode(200)
            .extract().path("computeEnvironmentArn");
    }

    private String createQueue(String name, String computeEnvironmentArn) {
        return givenJson("""
                {
                  "jobQueueName": "%s",
                  "priority": 1,
                  "computeEnvironmentOrder": [{
                    "order": 1,
                    "computeEnvironment": "%s"
                  }]
                }
                """.formatted(name, computeEnvironmentArn))
        .when()
            .post("/v1/createjobqueue")
        .then()
            .statusCode(200)
            .extract().path("jobQueueArn");
    }

    private String registerJobDefinition(String name, String commandJson, String environmentJson) {
        return givenJson("""
                {
                  "jobDefinitionName": "%s",
                  "type": "container",
                  "platformCapabilities": ["FARGATE"],
                  "containerProperties": {
                    "image": "public.ecr.aws/example/job:latest",
                    "command": %s,
                    "environment": %s,
                    "resourceRequirements": [
                      {"type":"VCPU","value":"1"},
                      {"type":"MEMORY","value":"512"}
                    ]
                  },
                  "retryStrategy": {"attempts": 2}
                }
                """.formatted(name, commandJson, environmentJson))
        .when()
            .post("/v1/registerjobdefinition")
        .then()
            .statusCode(200)
            .extract().path("jobDefinitionArn");
    }

    private String submit(String queueArn, String definitionArn, String jobName) {
        return givenJson("""
                {"jobName":"%s","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(jobName, queueArn, definitionArn))
        .when()
            .post("/v1/submitjob")
        .then()
            .statusCode(200)
            .extract().path("jobId");
    }

    private static String uniqueSuffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
