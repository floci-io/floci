package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.batch.model.BatchComputeEnvironment;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchJobDefinition;
import io.floci.aws.services.batch.model.BatchJobQueue;
import io.floci.aws.services.batch.model.BatchNodeExecution;
import io.floci.aws.services.batch.model.BatchRunResult;
import io.floci.aws.services.batch.model.BatchSchedulingPolicy;
import io.floci.aws.services.batch.model.BatchStatus;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BatchServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final List<String> COMMON_INVALID_MAX_RESULTS =
            List.of("0", "-1", "-2147483649", "2147483648", "4294967297");

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @Test
    void aJobRunsInTheFirstSubnetOfTheFirstComputeEnvironmentOfItsQueueThatNamesAny() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        when(runner.run(any(BatchJob.class), anyInt(), nullable(String.class)))
                .thenReturn(new BatchRunResult(0, null, "log-stream", 1L, 2L, false));
        BatchService service = dockerService(runner);
        String unmanaged = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"unmanaged-ce","type":"UNMANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String fargate = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"fargate-ce","type":"MANAGED",
                 "computeResources":{"type":"FARGATE","maxvCpus":4,"subnets":["subnet-a","subnet-b"],
                  "securityGroupIds":["sg-1"]}}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {"jobQueueName":"vpc-queue","priority":1,"computeEnvironmentOrder":[
                  {"order":2,"computeEnvironment":"%s"},{"order":1,"computeEnvironment":"%s"}]}
                """.formatted(fargate, unmanaged)), REGION).path("jobQueueArn").asString();
        String definitionArn = service.registerJobDefinition(json("""
                {"jobDefinitionName":"vpc-job","type":"container",
                 "containerProperties":{"image":"public.ecr.aws/example/job:latest"}}
                """), REGION).path("jobDefinitionArn").asString();

        String jobId = service.submitJob(json("""
                {"jobName":"vpc-submit","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        assertNotNull(waitForJobStatus(service, jobId, "SUCCEEDED"));
        verify(runner).run(any(BatchJob.class), eq(1), eq("subnet-a"));
    }

    @Test
    void dockerTimeoutFailsWithoutRetryingRemainingAttempts() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        when(runner.run(any(BatchJob.class), anyInt(), nullable(String.class)))
                .thenReturn(new BatchRunResult(137, "Job timed out", "log-stream", 1L, 2L, true));
        BatchService service = dockerService(runner);

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"timeout-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {
                  "jobQueueName":"timeout-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"timeout-job",
                  "type":"container",
                  "containerProperties":{"image":"public.ecr.aws/example/job:latest"},
                  "retryStrategy":{"attempts":3}
                }
                """), REGION).path("jobDefinitionArn").asString();

        String jobId = service.submitJob(json("""
                {
                  "jobName":"timeout-submit",
                  "jobQueue":"%s",
                  "jobDefinition":"%s",
                  "timeout":{"attemptDurationSeconds":60}
                }
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        JsonNode job = waitForJobStatus(service, jobId, "FAILED");
        assertNotNull(job);
        assertEquals("Job timed out", job.path("statusReason").asString());
        assertEquals(1, job.path("attempts").size());
        verify(runner, times(1)).run(any(BatchJob.class), anyInt(), nullable(String.class));
    }

    @Test
    void dockerRetriesFailedAttemptAndCanSucceed() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        when(runner.run(any(BatchJob.class), anyInt(), nullable(String.class)))
                .thenReturn(new BatchRunResult(1, "first failed", "log-1", 1L, 2L, false))
                .thenReturn(new BatchRunResult(0, null, "log-2", 3L, 4L, false));
        BatchService service = dockerService(runner);

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"retry-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {
                  "jobQueueName":"retry-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"retry-job",
                  "type":"container",
                  "containerProperties":{"image":"public.ecr.aws/example/job:latest"},
                  "retryStrategy":{"attempts":2}
                }
                """), REGION).path("jobDefinitionArn").asString();

        String jobId = service.submitJob(json("""
                {"jobName":"retry-submit","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        JsonNode job = waitForJobStatus(service, jobId, "SUCCEEDED");
        assertNotNull(job);
        assertEquals(2, job.path("attempts").size());
        assertEquals(0, job.path("attempts").get(1).path("container").path("exitCode").asInt());
        verify(runner, times(2)).run(any(BatchJob.class), anyInt(), nullable(String.class));
    }

    @Test
    void dockerRetryExhaustionFailsJobAndKeepsAttempts() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        when(runner.run(any(BatchJob.class), anyInt(), nullable(String.class)))
                .thenReturn(new BatchRunResult(1, "failed once", "log-1", 1L, 2L, false))
                .thenReturn(new BatchRunResult(2, "failed twice", "log-2", 3L, 4L, false));
        BatchService service = dockerService(runner);

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"exhaust-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {
                  "jobQueueName":"exhaust-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"exhaust-job",
                  "type":"container",
                  "containerProperties":{"image":"public.ecr.aws/example/job:latest"},
                  "retryStrategy":{"attempts":2}
                }
                """), REGION).path("jobDefinitionArn").asString();

        String jobId = service.submitJob(json("""
                {"jobName":"exhaust-submit","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        JsonNode job = waitForJobStatus(service, jobId, "FAILED");
        assertNotNull(job);
        assertEquals("failed twice", job.path("statusReason").asString());
        assertEquals(2, job.path("attempts").size());
        assertEquals(2, job.path("attempts").get(1).path("container").path("exitCode").asInt());
        verify(runner, times(2)).run(any(BatchJob.class), anyInt(), nullable(String.class));
    }

    @ParameterizedTest
    @CsvSource({
            "123, 123, a-job, b-job",
            "123, 124, b-job, a-job"
    })
    void listJobsOrdersPagesByNewestCreationTimeThenJobId(long firstCreatedAt, long secondCreatedAt,
                                                          String expectedFirstId, String expectedLastId) throws Exception {
        ReverseScanJobStorage jobStore = new ReverseScanJobStorage();
        BatchService service = immediateService(jobStore);

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"page-tie-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {
                  "jobQueueName":"page-tie-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"page-tie-job",
                  "type":"container",
                  "containerProperties":{"image":"public.ecr.aws/example/job:latest"}
                }
                """), REGION).path("jobDefinitionArn").asString();

        service.submitJob(json("""
                {"jobName":"page-tie-first","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION);
        service.submitJob(json("""
                {"jobName":"page-tie-second","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION);

        List<BatchJob> jobs = jobStore.scan(k -> true);
        assertEquals(2, jobs.size());
        BatchJob secondInserted = jobs.get(0);
        BatchJob firstInserted = jobs.get(1);
        secondInserted.setCreatedAt(secondCreatedAt);
        secondInserted.setJobId("b-job");
        firstInserted.setCreatedAt(firstCreatedAt);
        firstInserted.setJobId("a-job");

        JsonNode firstPage = service.listJobs(json("""
                {"jobQueue":"%s","jobStatus":"SUCCEEDED","maxResults":1}
                """.formatted(queueArn)));
        assertEquals(expectedFirstId, firstPage.path("jobSummaryList").get(0).path("jobId").asString());

        JsonNode secondPage = service.listJobs(json("""
                {"jobQueue":"%s","jobStatus":"SUCCEEDED","maxResults":1,"nextToken":"%s"}
                """.formatted(queueArn, firstPage.path("nextToken").asString())));
        assertEquals(expectedLastId, secondPage.path("jobSummaryList").get(0).path("jobId").asString());
    }

    @Test
    void updateJobQueueChangesPriorityStateAndComputeEnvironmentOrder() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        String firstComputeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"update-ce-1","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String secondComputeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"update-ce-2","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {
                  "jobQueueName":"update-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(firstComputeArn)), REGION).path("jobQueueArn").asString();

        JsonNode updated = service.updateJobQueue(json("""
                {
                  "jobQueue":"update-queue",
                  "state":"DISABLED",
                  "priority":5,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(secondComputeArn)));
        assertEquals("update-queue", updated.path("jobQueueName").asString());
        assertEquals(queueArn, updated.path("jobQueueArn").asString());

        JsonNode detail = service.describeJobQueues(json("""
                {"jobQueues":["%s"]}
                """.formatted(queueArn))).path("jobQueues").get(0);
        assertEquals("DISABLED", detail.path("state").asString());
        assertEquals(5, detail.path("priority").asInt());
        assertEquals(secondComputeArn,
                detail.path("computeEnvironmentOrder").get(0).path("computeEnvironment").asString());
    }

    @Test
    void updateJobQueueRejectsUnknownQueue() {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        AwsException e = assertThrows(AwsException.class, () -> service.updateJobQueue(json("""
                {"jobQueue":"missing-queue","priority":2}
                """)));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void deleteJobQueueRejectsEnabledQueue() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"delete-enabled-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        service.createJobQueue(json("""
                {
                  "jobQueueName":"delete-enabled-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.deleteJobQueue(json("""
                {"jobQueue":"delete-enabled-queue"}
                """)));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void deleteJobQueueRemovesDisabledQueueAndToleratesRepeatDeletes() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"delete-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {
                  "jobQueueName":"delete-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();

        service.updateJobQueue(json("""
                {"jobQueue":"delete-queue","state":"DISABLED"}
                """));
        JsonNode deleted = service.deleteJobQueue(json("""
                {"jobQueue":"delete-queue"}
                """));
        assertEquals(0, deleted.size());

        JsonNode queues = service.describeJobQueues(json("""
                {"jobQueues":["%s"]}
                """.formatted(queueArn))).path("jobQueues");
        assertEquals(0, queues.size());

        JsonNode repeated = service.deleteJobQueue(json("""
                {"jobQueue":"delete-queue"}
                """));
        assertEquals(0, repeated.size());
    }

    @Test
    void describeResourcesRejectInvalidMaxResults() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        List<Executable> checks = new ArrayList<>();
        List<String> rawValues = new ArrayList<>(COMMON_INVALID_MAX_RESULTS);
        rawValues.addAll(List.of("101", "\"1\"", "1.5", "true"));

        for (String resultField : List.of("computeEnvironments", "jobQueues", "jobDefinitions")) {
            for (String rawValue : rawValues) {
                ObjectNode request = json("{\"maxResults\":" + rawValue + "}");
                checks.add(() -> {
                    AwsException error = assertThrows(AwsException.class,
                            () -> describeResources(service, resultField, request),
                            resultField + " maxResults=" + rawValue);
                    assertEquals("ClientException", error.getErrorCode());
                    if (List.of("0", "-1", "101").contains(rawValue)) {
                        assertEquals("maxResults must be between 1 and 100", error.getMessage());
                    }
                });
            }
        }
        assertAll(checks);
    }

    @Test
    void describeResourcesDefaultToOneHundredResults() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        for (int index = 0; index < 101; index++) {
            String computeArn = service.createComputeEnvironment(json("""
                    {"computeEnvironmentName":"describe-ce-%d","type":"UNMANAGED"}
                    """.formatted(index)), REGION).path("computeEnvironmentArn").asString();
            service.createJobQueue(json("""
                    {"jobQueueName":"describe-queue-%d","priority":1,
                     "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]}
                    """.formatted(index, computeArn)), REGION);
            service.registerJobDefinition(json("""
                    {"jobDefinitionName":"describe-definition-%d","type":"container",
                     "containerProperties":{"image":"public.ecr.aws/example/job:latest"}}
                    """.formatted(index)), REGION);
        }

        for (String resultField : List.of("computeEnvironments", "jobQueues", "jobDefinitions")) {
            ObjectNode first = describeResources(service, resultField, objectMapper.createObjectNode());
            assertEquals(100, first.path(resultField).size(), resultField);
            assertEquals("100", first.path("nextToken").asString(), resultField);

            ObjectNode continuation = objectMapper.createObjectNode();
            continuation.put("nextToken", first.path("nextToken").asString());
            ObjectNode second = describeResources(service, resultField, continuation);
            assertEquals(1, second.path(resultField).size(), resultField);
            assertTrue(second.path("nextToken").isMissingNode(), resultField);
        }
    }

    @Test
    void updateComputeEnvironmentChangesStateServiceRoleAndComputeResources() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        String computeArn = service.createComputeEnvironment(json("""
                {
                  "computeEnvironmentName":"update-ce",
                  "type":"MANAGED",
                  "computeResources":{"type":"EC2","minvCpus":0,"maxvCpus":4,"instanceTypes":["optimal"]}
                }
                """), REGION).path("computeEnvironmentArn").asString();

        JsonNode updated = service.updateComputeEnvironment(json("""
                {
                  "computeEnvironment":"update-ce",
                  "state":"DISABLED",
                  "serviceRole":"arn:aws:iam::000000000000:role/BatchServiceRole",
                  "computeResources":{"maxvCpus":8,"desiredvCpus":2}
                }
                """));
        assertEquals("update-ce", updated.path("computeEnvironmentName").asString());
        assertEquals(computeArn, updated.path("computeEnvironmentArn").asString());

        JsonNode detail = service.describeComputeEnvironments(json("""
                {"computeEnvironments":["%s"]}
                """.formatted(computeArn))).path("computeEnvironments").get(0);
        assertEquals("DISABLED", detail.path("state").asString());
        assertEquals("arn:aws:iam::000000000000:role/BatchServiceRole", detail.path("serviceRole").asString());
        // Partial update: only the sent fields change, minvCpus/instanceTypes survive untouched.
        assertEquals(0, detail.path("computeResources").path("minvCpus").asInt());
        assertEquals(8, detail.path("computeResources").path("maxvCpus").asInt());
        assertEquals(2, detail.path("computeResources").path("desiredvCpus").asInt());
        assertEquals("optimal", detail.path("computeResources").path("instanceTypes").get(0).asString());
    }

    @Test
    void updateComputeEnvironmentRejectsUnknownEnvironment() {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        AwsException e = assertThrows(AwsException.class, () -> service.updateComputeEnvironment(json("""
                {"computeEnvironment":"missing-ce","state":"DISABLED"}
                """)));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void updateComputeEnvironmentRejectsInvalidState() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"invalid-state-ce","type":"MANAGED"}
                """), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.updateComputeEnvironment(json("""
                {"computeEnvironment":"invalid-state-ce","state":"SUSPENDED"}
                """)));
        assertEquals("ClientException", e.getErrorCode());

        // Rejected before being written: the environment is still ENABLED, not stuck holding
        // an invalid value DeleteComputeEnvironment could never match against.
        JsonNode detail = service.describeComputeEnvironments(json("""
                {"computeEnvironments":["invalid-state-ce"]}
                """)).path("computeEnvironments").get(0);
        assertEquals("ENABLED", detail.path("state").asString());
    }

    @Test
    void createComputeEnvironmentRejectsInvalidState() {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        AwsException e = assertThrows(AwsException.class, () -> service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"bad-create-ce","type":"MANAGED","state":"SUSPENDED"}
                """), REGION));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void deleteComputeEnvironmentRejectsEnabledEnvironment() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"delete-enabled-ce","type":"MANAGED"}
                """), REGION);

        AwsException e = assertThrows(AwsException.class, () -> service.deleteComputeEnvironment(json("""
                {"computeEnvironment":"delete-enabled-ce"}
                """)));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void deleteComputeEnvironmentRejectsEnvironmentStillAttachedToJobQueue() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"attached-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        service.createJobQueue(json("""
                {
                  "jobQueueName":"attached-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION);
        service.updateComputeEnvironment(json("""
                {"computeEnvironment":"attached-ce","state":"DISABLED"}
                """));

        AwsException e = assertThrows(AwsException.class, () -> service.deleteComputeEnvironment(json("""
                {"computeEnvironment":"attached-ce"}
                """)));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void deleteComputeEnvironmentRemovesDisabledEnvironmentAndToleratesRepeatDeletes() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"delete-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();

        service.updateComputeEnvironment(json("""
                {"computeEnvironment":"delete-ce","state":"DISABLED"}
                """));
        JsonNode deleted = service.deleteComputeEnvironment(json("""
                {"computeEnvironment":"delete-ce"}
                """));
        assertEquals(0, deleted.size());

        JsonNode envs = service.describeComputeEnvironments(json("""
                {"computeEnvironments":["%s"]}
                """.formatted(computeArn))).path("computeEnvironments");
        assertEquals(0, envs.size());

        JsonNode repeated = service.deleteComputeEnvironment(json("""
                {"computeEnvironment":"delete-ce"}
                """));
        assertEquals(0, repeated.size());
    }

    @Test
    void submitArrayJobFansOutChildrenAndAggregatesStatus() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"array-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {
                  "jobQueueName":"array-queue",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"array-job",
                  "type":"container",
                  "containerProperties":{"image":"public.ecr.aws/example/job:latest"}
                }
                """), REGION).path("jobDefinitionArn").asString();

        JsonNode submitted = service.submitJob(json("""
                {
                  "jobName":"array-submit",
                  "jobQueue":"%s",
                  "jobDefinition":"%s",
                  "arrayProperties":{"size":3}
                }
                """.formatted(queueArn, definitionArn)), REGION);
        String parentId = submitted.path("jobId").asString();

        JsonNode parent = service.describeJobs(json("""
                {"jobs":["%s"]}
                """.formatted(parentId))).path("jobs").get(0);
        assertEquals("SUCCEEDED", parent.path("status").asString());
        assertEquals(3, parent.path("arrayProperties").path("size").asInt());
        assertEquals(3, parent.path("arrayProperties").path("statusSummary").path("SUCCEEDED").asInt());
        assertEquals(0, parent.path("container").size());

        JsonNode child = service.describeJobs(json("""
                {"jobs":["%s:1"]}
                """.formatted(parentId))).path("jobs").get(0);
        assertEquals("SUCCEEDED", child.path("status").asString());
        assertEquals(1, child.path("arrayProperties").path("index").asInt());
        assertEquals("array-submit", child.path("jobName").asString());

        JsonNode childList = service.listJobs(json("""
                {"arrayJobId":"%s"}
                """.formatted(parentId))).path("jobSummaryList");
        assertEquals(3, childList.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(i, childList.get(i).path("arrayProperties").path("index").asInt());
        }

        JsonNode queueList = service.listJobs(json("""
                {"jobQueue":"%s","jobStatus":"SUCCEEDED"}
                """.formatted(queueArn))).path("jobSummaryList");
        long matchingParents = 0;
        for (JsonNode summary : queueList) {
            if (parentId.equals(summary.path("jobId").asString())) {
                matchingParents++;
            }
            assertEquals(false, summary.path("jobId").asString().contains(":"));
        }
        assertEquals(1, matchingParents);
    }

    @Test
    void submitArrayJobRejectsSizeOutOfBounds() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"array-bounds-job",
                  "type":"container",
                  "containerProperties":{"image":"public.ecr.aws/example/job:latest"}
                }
                """), REGION).path("jobDefinitionArn").asString();

        AwsException tooSmall = assertThrows(AwsException.class, () -> service.submitJob(json("""
                {"jobName":"too-small","jobQueue":"%s","jobDefinition":"%s","arrayProperties":{"size":1}}
                """.formatted(queueArn, definitionArn)), REGION));
        assertEquals("ClientException", tooSmall.getErrorCode());

        AwsException tooBig = assertThrows(AwsException.class, () -> service.submitJob(json("""
                {"jobName":"too-big","jobQueue":"%s","jobDefinition":"%s","arrayProperties":{"size":10001}}
                """.formatted(queueArn, definitionArn)), REGION));
        assertEquals("ClientException", tooBig.getErrorCode());
    }

    @Test
    void listJobsRequiresExactlyOneSelector() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = arrayReadyQueue(service);

        AwsException none = assertThrows(AwsException.class, () -> service.listJobs(json("{}")));
        assertEquals("ClientException", none.getErrorCode());

        AwsException both = assertThrows(AwsException.class, () -> service.listJobs(json("""
                {"jobQueue":"%s","arrayJobId":"some-id"}
                """.formatted(queueArn))));
        assertEquals("ClientException", both.getErrorCode());
    }

    @Test
    void listJobsRejectsInvalidMaxResultsForEverySelector() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = arrayReadyQueue(service);
        List<Executable> checks = new ArrayList<>();

        for (String selector : List.of("jobQueue", "arrayJobId", "multiNodeJobId")) {
            String value = "jobQueue".equals(selector) ? queueArn : "missing-job";
            for (String rawValue : COMMON_INVALID_MAX_RESULTS) {
                ObjectNode request = json("{\"maxResults\":" + rawValue + "}");
                request.put(selector, value);

                checks.add(() -> {
                    AwsException error = assertThrows(AwsException.class, () -> service.listJobs(request),
                            selector + " maxResults=" + rawValue);
                    assertEquals("ClientException", error.getErrorCode());
                });
            }
        }
        assertAll(checks);
    }

    @Test
    void registerMultiNodeJobDefinitionValidatesRangeCoverage() {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        AwsException e = assertThrows(AwsException.class, () -> service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"gap-def",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":3,
                    "mainNode":0,
                    "nodeRangeProperties":[
                      {"targetNodes":"0:0","container":{"image":"main:latest"}}
                    ]
                  }
                }
                """), REGION));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void registerMultiNodeJobDefinitionRejectsContainerProperties() {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        AwsException e = assertThrows(AwsException.class, () -> service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"mixed-def",
                  "type":"multinode",
                  "containerProperties":{"image":"solo:latest"},
                  "nodeProperties":{
                    "numNodes":2,
                    "mainNode":0,
                    "nodeRangeProperties":[{"targetNodes":"0:1","container":{"image":"worker:latest"}}]
                  }
                }
                """), REGION));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void submitMultiNodeJobRunsAllNodesAndSucceeds() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"mnp-job",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":2,
                    "mainNode":0,
                    "nodeRangeProperties":[
                      {"targetNodes":"0:0","container":{"image":"main:latest"}},
                      {"targetNodes":"1:1","container":{"image":"worker:latest"}}
                    ]
                  }
                }
                """), REGION).path("jobDefinitionArn").asString();

        String jobId = service.submitJob(json("""
                {"jobName":"mnp-submit","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        JsonNode job = waitForJobStatus(service, jobId, "SUCCEEDED");
        assertNotNull(job);
        assertEquals(2, job.path("nodeProperties").path("numNodes").asInt());
        assertEquals(0, job.path("nodeProperties").path("mainNode").asInt());
        assertEquals(1, job.path("attempts").size());
        assertEquals(0, job.path("container").size());

        JsonNode nodes = service.listJobs(json("""
                {"multiNodeJobId":"%s"}
                """.formatted(jobId))).path("jobSummaryList");
        assertEquals(2, nodes.size());
        assertEquals(0, nodes.get(0).path("nodeProperties").path("nodeIndex").asInt());
        assertEquals(true, nodes.get(0).path("nodeProperties").path("isMainNode").asBoolean());
        assertEquals(1, nodes.get(1).path("nodeProperties").path("nodeIndex").asInt());
        assertEquals(false, nodes.get(1).path("nodeProperties").path("isMainNode").asBoolean());
    }

    @Test
    void submitMultiNodeJobSucceedsWhenOnlyAChildNodeFails() throws Exception {
        // AWS determines the job's outcome solely from the main node, per the MNP user guide.
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        when(runner.run(any(BatchJob.class), anyInt(), any(BatchNodeExecution.class), nullable(String.class)))
                .thenAnswer(invocation -> {
                    BatchNodeExecution node = invocation.getArgument(2);
                    return node.getNodeIndex() == 1
                            ? new BatchRunResult(3, "worker crashed", "log-1", 1L, 2L, false)
                            : new BatchRunResult(0, null, "log-0", 1L, 2L, false);
                });
        BatchService service = dockerService(runner);
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"mnp-child-fail-job",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":2,
                    "mainNode":0,
                    "nodeRangeProperties":[{"targetNodes":"0:1","container":{"image":"worker:latest"}}]
                  }
                }
                """), REGION).path("jobDefinitionArn").asString();

        String jobId = service.submitJob(json("""
                {"jobName":"mnp-child-fail-submit","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        JsonNode job = waitForJobStatus(service, jobId, "SUCCEEDED");
        assertNotNull(job);
        verify(runner, times(2)).run(any(BatchJob.class), anyInt(), any(BatchNodeExecution.class), nullable(String.class));

        JsonNode nodes = service.listJobs(json("""
                {"multiNodeJobId":"%s"}
                """.formatted(jobId))).path("jobSummaryList");
        assertEquals(3, nodes.get(1).path("container").path("exitCode").asInt());
    }

    @Test
    void submitMultiNodeJobFailsWhenTheMainNodeFails() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        when(runner.run(any(BatchJob.class), anyInt(), any(BatchNodeExecution.class), nullable(String.class)))
                .thenAnswer(invocation -> {
                    BatchNodeExecution node = invocation.getArgument(2);
                    return node.isMainNode()
                            ? new BatchRunResult(3, "main crashed", "log-0", 1L, 2L, false)
                            : new BatchRunResult(0, null, "log-1", 1L, 2L, false);
                });
        BatchService service = dockerService(runner);
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"mnp-main-fail-job",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":2,
                    "mainNode":0,
                    "nodeRangeProperties":[{"targetNodes":"0:1","container":{"image":"worker:latest"}}]
                  }
                }
                """), REGION).path("jobDefinitionArn").asString();

        String jobId = service.submitJob(json("""
                {"jobName":"mnp-main-fail-submit","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        JsonNode job = waitForJobStatus(service, jobId, "FAILED");
        assertNotNull(job);
        assertEquals("main crashed", job.path("statusReason").asString());
        verify(runner, times(2)).run(any(BatchJob.class), anyInt(), any(BatchNodeExecution.class), nullable(String.class));
    }

    @Test
    void submitMultiNodeJobRejectsContainerOverrides() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"mnp-overrides-job",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":1,
                    "mainNode":0,
                    "nodeRangeProperties":[{"targetNodes":"0:0","container":{"image":"main:latest"}}]
                  }
                }
                """), REGION).path("jobDefinitionArn").asString();

        AwsException e = assertThrows(AwsException.class, () -> service.submitJob(json("""
                {
                  "jobName":"mnp-overrides-submit","jobQueue":"%s","jobDefinition":"%s",
                  "containerOverrides":{"command":["nope"]}
                }
                """.formatted(queueArn, definitionArn)), REGION));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void submitJobRejectsArrayPropertiesForMultiNodeJobDefinition() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"mnp-array-job",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":1,
                    "mainNode":0,
                    "nodeRangeProperties":[{"targetNodes":"0:0","container":{"image":"main:latest"}}]
                  }
                }
                """), REGION).path("jobDefinitionArn").asString();

        AwsException e = assertThrows(AwsException.class, () -> service.submitJob(json("""
                {"jobName":"mnp-array-submit","jobQueue":"%s","jobDefinition":"%s","arrayProperties":{"size":2}}
                """.formatted(queueArn, definitionArn)), REGION));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void nodeOverridesNumNodesRequiresAnOpenEndedRange() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"mnp-closed-range-job",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":2,
                    "mainNode":0,
                    "nodeRangeProperties":[{"targetNodes":"0:1","container":{"image":"worker:latest"}}]
                  }
                }
                """), REGION).path("jobDefinitionArn").asString();

        AwsException e = assertThrows(AwsException.class, () -> service.submitJob(json("""
                {
                  "jobName":"mnp-closed-range-submit","jobQueue":"%s","jobDefinition":"%s",
                  "nodeOverrides":{"numNodes":4}
                }
                """.formatted(queueArn, definitionArn)), REGION));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void cancelJobFailsRunnableJobWithRequestedReason() throws Exception {
        InMemoryStorage<String, BatchJob> jobStore = new InMemoryStorage<>();
        BatchService service = service("immediate", jobStore, mock(BatchDockerRunner.class));
        BatchJob job = storedJob("cancel-runnable", BatchStatus.RUNNABLE);
        jobStore.put(job.getJobId(), job);

        service.cancelJob(json("""
                {"jobId":"cancel-runnable","reason":"No longer needed"}
                """));

        JsonNode detail = service.describeJobs(json("""
                {"jobs":["cancel-runnable"]}
                """)).path("jobs").get(0);
        assertEquals("FAILED", detail.path("status").asString());
        assertEquals("No longer needed", detail.path("statusReason").asString());
        assertTrue(detail.path("stoppedAt").asLong() > 0);
    }

    @Test
    void cancelJobDoesNotStopRunningJob() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        CountDownLatch runStarted = new CountDownLatch(1);
        CountDownLatch releaseRun = new CountDownLatch(1);
        when(runner.run(any(BatchJob.class), anyInt(), nullable(String.class))).thenAnswer(invocation -> {
            runStarted.countDown();
            assertTrue(releaseRun.await(2, TimeUnit.SECONDS));
            return new BatchRunResult(0, null, "log-stream", 1L, 2L, false);
        });
        BatchService service = dockerService(runner);
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"cancel-running-job",
                  "type":"container",
                  "containerProperties":{"image":"job:latest"}
                }
                """), REGION).path("jobDefinitionArn").asString();
        String jobId = service.submitJob(json("""
                {"jobName":"cancel-running","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        assertTrue(runStarted.await(2, TimeUnit.SECONDS));
        try {
            service.cancelJob(json("""
                    {"jobId":"%s","reason":"Too late to cancel"}
                    """.formatted(jobId)));
            JsonNode running = service.describeJobs(json("""
                    {"jobs":["%s"]}
                    """.formatted(jobId))).path("jobs").get(0);
            assertEquals("RUNNING", running.path("status").asString());
            verify(runner, never()).requestStop(jobId);
            verify(runner, never()).stopJob(jobId);
        } finally {
            releaseRun.countDown();
        }
        assertNotNull(waitForJobStatus(service, jobId, "SUCCEEDED"));
    }

    @Test
    void terminateJobStopsRunningContainerAndPreservesRequestedReason() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        CountDownLatch runStarted = new CountDownLatch(1);
        CountDownLatch stopRequested = new CountDownLatch(1);
        when(runner.run(any(BatchJob.class), anyInt(), nullable(String.class))).thenAnswer(invocation -> {
            runStarted.countDown();
            assertTrue(stopRequested.await(2, TimeUnit.SECONDS));
            return new BatchRunResult(137, "Job terminated", "log-stream", 1L, 2L, false);
        });
        doAnswer(invocation -> {
            stopRequested.countDown();
            return null;
        }).when(runner).requestStop(any(String.class));
        BatchService service = dockerService(runner);
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"terminate-running-job",
                  "type":"container",
                  "containerProperties":{"image":"job:latest"}
                }
                """), REGION).path("jobDefinitionArn").asString();
        String jobId = service.submitJob(json("""
                {"jobName":"terminate-running","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        assertTrue(runStarted.await(2, TimeUnit.SECONDS));
        service.terminateJob(json("""
                {"jobId":"%s","reason":"Operator requested shutdown"}
                """.formatted(jobId)));

        JsonNode failed = waitForJobStatus(service, jobId, "FAILED");
        assertNotNull(failed);
        assertEquals("Operator requested shutdown", failed.path("statusReason").asString());
        JsonNode failedWithAttempt = waitForJobAttemptCount(service, jobId, 1);
        assertNotNull(failedWithAttempt);
        assertEquals(137, failedWithAttempt.path("attempts").get(0).path("container").path("exitCode").asInt());
        assertEquals("Operator requested shutdown", failedWithAttempt.path("statusReason").asString());
        verify(runner).requestStop(jobId);
        verify(runner).stopJob(jobId);
    }

    @Test
    void jobControlValidatesRequiredFieldsReasonLimitAndUnknownJobs() throws Exception {
        InMemoryStorage<String, BatchJob> jobStore = new InMemoryStorage<>();
        BatchService service = immediateService(jobStore);

        AwsException missingJobId = assertThrows(AwsException.class, () -> service.cancelJob(json("""
                {"reason":"No longer needed"}
                """)));
        assertEquals("ClientException", missingJobId.getErrorCode());
        assertEquals("jobId is required", missingJobId.getMessage());

        AwsException missingReason = assertThrows(AwsException.class, () -> service.terminateJob(json("""
                {"jobId":"job-1"}
                """)));
        assertEquals("ClientException", missingReason.getErrorCode());
        assertEquals("reason is required", missingReason.getMessage());

        BatchJob boundaryJob = storedJob("boundary-job", BatchStatus.RUNNABLE);
        jobStore.put(boundaryJob.getJobId(), boundaryJob);
        String boundaryReason = "x".repeat(1024);
        service.cancelJob(json("""
                {"jobId":"boundary-job","reason":"%s"}
                """.formatted(boundaryReason)));
        JsonNode boundaryDetail = service.describeJobs(json("""
                {"jobs":["boundary-job"]}
                """)).path("jobs").get(0);
        assertEquals(boundaryReason, boundaryDetail.path("statusReason").asString());

        BatchJob overLimitJob = storedJob("over-limit-job", BatchStatus.RUNNABLE);
        jobStore.put(overLimitJob.getJobId(), overLimitJob);
        AwsException overLimit = assertThrows(AwsException.class, () -> service.cancelJob(json("""
                {"jobId":"over-limit-job","reason":"%s"}
                """.formatted("x".repeat(1025)))));
        assertEquals("ClientException", overLimit.getErrorCode());

        AwsException unknownJob = assertThrows(AwsException.class, () -> service.terminateJob(json("""
                {"jobId":"unknown-job","reason":"Stop requested"}
                """)));
        assertEquals("ClientException", unknownJob.getErrorCode());
        assertEquals("Job not found: unknown-job", unknownJob.getMessage());
    }

    @Test
    void jobControlIsIdempotentForTerminalJobs() throws Exception {
        InMemoryStorage<String, BatchJob> jobStore = new InMemoryStorage<>();
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        BatchService service = service("docker", jobStore, runner);
        BatchJob succeeded = storedJob("succeeded-job", BatchStatus.SUCCEEDED);
        succeeded.setStatusReason("Job completed successfully");
        BatchJob failed = storedJob("failed-job", BatchStatus.FAILED);
        failed.setStatusReason("Original failure");
        jobStore.put(succeeded.getJobId(), succeeded);
        jobStore.put(failed.getJobId(), failed);

        service.cancelJob(json("""
                {"jobId":"succeeded-job","reason":"Cancel again"}
                """));
        service.terminateJob(json("""
                {"jobId":"failed-job","reason":"Terminate again"}
                """));

        JsonNode jobs = service.describeJobs(json("""
                {"jobs":["succeeded-job","failed-job"]}
                """)).path("jobs");
        assertEquals("SUCCEEDED", jobs.get(0).path("status").asString());
        assertEquals("Job completed successfully", jobs.get(0).path("statusReason").asString());
        assertEquals("FAILED", jobs.get(1).path("status").asString());
        assertEquals("Original failure", jobs.get(1).path("statusReason").asString());
        verify(runner, never()).requestStop(any(String.class));
        verify(runner, never()).stopJob(any(String.class));
    }

    @Test
    void terminateMultiNodeJobStopsNodesAndPreservesRequestedReason() throws Exception {
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        CountDownLatch nodesStarted = new CountDownLatch(2);
        CountDownLatch stopRequested = new CountDownLatch(1);
        when(runner.run(any(BatchJob.class), anyInt(), any(BatchNodeExecution.class), nullable(String.class)))
                .thenAnswer(invocation -> {
                    BatchNodeExecution node = invocation.getArgument(2);
                    nodesStarted.countDown();
                    assertTrue(stopRequested.await(2, TimeUnit.SECONDS));
                    return new BatchRunResult(137, "Job terminated", "log-" + node.getNodeIndex(),
                            1L, 2L, false);
                });
        doAnswer(invocation -> {
            stopRequested.countDown();
            return null;
        }).when(runner).requestStop(any(String.class));
        BatchService service = dockerService(runner);
        String queueArn = arrayReadyQueue(service);
        String definitionArn = service.registerJobDefinition(json("""
                {
                  "jobDefinitionName":"terminate-mnp-job",
                  "type":"multinode",
                  "nodeProperties":{
                    "numNodes":2,
                    "mainNode":0,
                    "nodeRangeProperties":[{"targetNodes":"0:1","container":{"image":"worker:latest"}}]
                  }
                }
                """), REGION).path("jobDefinitionArn").asString();
        String jobId = service.submitJob(json("""
                {"jobName":"terminate-mnp","jobQueue":"%s","jobDefinition":"%s"}
                """.formatted(queueArn, definitionArn)), REGION).path("jobId").asString();

        assertTrue(nodesStarted.await(2, TimeUnit.SECONDS));
        service.terminateJob(json("""
                {"jobId":"%s","reason":"Stop every node"}
                """.formatted(jobId)));

        JsonNode failedWithAttempt = waitForJobAttemptCount(service, jobId, 1);
        assertNotNull(failedWithAttempt);
        assertEquals("FAILED", failedWithAttempt.path("status").asString());
        assertEquals("Stop every node", failedWithAttempt.path("statusReason").asString());
        JsonNode nodes = service.listJobs(json("""
                {"multiNodeJobId":"%s"}
                """.formatted(jobId))).path("jobSummaryList");
        assertEquals(137, nodes.get(0).path("container").path("exitCode").asInt());
        assertEquals(137, nodes.get(1).path("container").path("exitCode").asInt());
        verify(runner).requestStop(jobId);
        verify(runner).stopJob(jobId);
    }

    @Test
    void terminateArrayParentFailsAndStopsEveryNonterminalChild() throws Exception {
        InMemoryStorage<String, BatchJob> jobStore = new InMemoryStorage<>();
        BatchDockerRunner runner = mock(BatchDockerRunner.class);
        BatchService service = service("docker", jobStore, runner);
        BatchJob parent = storedJob("array-parent", BatchStatus.SUBMITTED);
        parent.setArraySize(2);
        BatchJob first = storedJob("array-parent:0", BatchStatus.RUNNABLE);
        first.setArrayJobId(parent.getJobId());
        first.setArrayIndex(0);
        BatchJob second = storedJob("array-parent:1", BatchStatus.RUNNING);
        second.setArrayJobId(parent.getJobId());
        second.setArrayIndex(1);
        jobStore.put(parent.getJobId(), parent);
        jobStore.put(first.getJobId(), first);
        jobStore.put(second.getJobId(), second);

        service.terminateJob(json("""
                {"jobId":"array-parent","reason":"Stop the array"}
                """));

        JsonNode detail = service.describeJobs(json("""
                {"jobs":["array-parent","array-parent:0","array-parent:1"]}
                """)).path("jobs");
        assertEquals("FAILED", detail.get(0).path("status").asString());
        assertEquals("Stop the array", detail.get(0).path("statusReason").asString());
        assertEquals("FAILED", detail.get(1).path("status").asString());
        assertEquals("FAILED", detail.get(2).path("status").asString());
        verify(runner).requestStop("array-parent:1");
        verify(runner, never()).stopJob("array-parent:0");
        verify(runner).stopJob("array-parent:1");
    }

    private String arrayReadyQueue(BatchService service) throws Exception {
        String suffix = UUID.randomUUID().toString();
        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"ce-%s","type":"MANAGED"}
                """.formatted(suffix)), REGION).path("computeEnvironmentArn").asString();
        return service.createJobQueue(json("""
                {
                  "jobQueueName":"queue-%s",
                  "priority":1,
                  "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]
                }
                """.formatted(suffix, computeArn)), REGION).path("jobQueueArn").asString();
    }

    // ── teardown (one hold of the lock: look-up, disable, delete) ────────────

    @Test
    void teardownDisablesAndDeletesAnEnabledComputeEnvironmentAndIsIdempotent() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"td-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        assertEquals("ENABLED", service.describeComputeEnvironments(json(
                "{\"computeEnvironments\":[\"td-ce\"]}")).path("computeEnvironments").get(0).path("state").asString());

        assertTrue(service.teardownComputeEnvironment(arn), "an ENABLED environment is disabled then deleted");
        assertTrue(service.describeComputeEnvironments(json("{\"computeEnvironments\":[\"td-ce\"]}"))
                .path("computeEnvironments").isEmpty());
        assertFalse(service.teardownComputeEnvironment(arn), "a repeat counts the environment as gone");
    }

    @Test
    void teardownRefusesAComputeEnvironmentStillAttachedToAQueueUntilTheQueueIsGone() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"td-attached-ce","type":"MANAGED"}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {"jobQueueName":"td-queue","priority":1,
                 "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]}
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();

        AwsException refused = assertThrows(AwsException.class,
                () -> service.teardownComputeEnvironment(computeArn));
        assertTrue(refused.getMessage().contains("still associated with a job queue"), refused.getMessage());
        // The refused teardown left the environment behind, disabled, exactly as AWS would.
        assertEquals("DISABLED", service.describeComputeEnvironments(json(
                "{\"computeEnvironments\":[\"td-attached-ce\"]}")).path("computeEnvironments").get(0).path("state").asString());

        assertTrue(service.teardownJobQueue(queueArn), "an ENABLED queue is disabled then deleted");
        assertFalse(service.teardownJobQueue(queueArn));
        assertTrue(service.teardownComputeEnvironment(computeArn));
    }

    @Test
    void teardownDeregistersAnActiveJobDefinitionOnce() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.registerJobDefinition(json("""
                {"jobDefinitionName":"td-def","type":"container",
                 "containerProperties":{"image":"public.ecr.aws/example/job:latest"}}
                """), REGION).path("jobDefinitionArn").asString();

        assertTrue(service.teardownJobDefinition(arn));
        assertEquals("INACTIVE", service.describeJobDefinitions(json("{\"jobDefinitions\":[\"" + arn + "\"]}"))
                .path("jobDefinitions").get(0).path("status").asString());
        assertFalse(service.teardownJobDefinition(arn), "an INACTIVE revision counts as gone");
        assertFalse(service.teardownJobDefinition("arn:aws:batch:us-east-1:000000000000:job-definition/never:1"));
    }

    // ── tags ─────────────────────────────────────────────────────────────────

    /** TagResource obeys the create-time tag rules, on the request and on the merged result. */
    @Test
    void tagResourceEnforcesTheCreateTimeTagRulesOnTheRequestAndTheMergedResult() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String queueArn = createTaggedQueue(service, "rules-queue", Map.of("team", "a"));

        assertEquals("ClientException", assertThrows(AwsException.class,
                () -> service.tagResource(queueArn, Map.of("aws:cloudformation:stack-name", "x"))).getErrorCode());
        assertThrows(AwsException.class, () -> service.tagResource(queueArn, Map.of("k".repeat(129), "v")));
        assertThrows(AwsException.class, () -> service.tagResource(queueArn, Map.of("k", "v".repeat(257))));
        assertThrows(AwsException.class, () -> service.tagResource(queueArn, tagsNumbered(0, 51)));

        service.tagResource(queueArn, tagsNumbered(0, 39));
        assertEquals(40, service.listTagsForResource(queueArn).size());
        assertThrows(AwsException.class, () -> service.tagResource(queueArn, tagsNumbered(39, 59)),
                "a request that fits on its own must not push the resource past 50 tags");
        assertEquals(40, service.listTagsForResource(queueArn).size(), "a rejected request stores nothing");
        service.tagResource(queueArn, tagsNumbered(39, 49));
        assertEquals(50, service.listTagsForResource(queueArn).size());

        assertThrows(AwsException.class, () -> service.untagResource(queueArn,
                tagsNumbered(0, 51).keySet().stream().toList()));
        service.untagResource(queueArn, tagsNumbered(0, 49).keySet().stream().toList());
        assertEquals(Map.of("team", "a"), service.listTagsForResource(queueArn));
    }

    private static Map<String, String> tagsNumbered(int from, int toExclusive) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = from; i < toExclusive; i++) {
            tags.put("k" + i, "v");
        }
        return tags;
    }

    private String createTaggedQueue(BatchService service, String name, Map<String, String> tags) throws Exception {
        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"%s-ce","type":"MANAGED"}
                """.formatted(name)), REGION).path("computeEnvironmentArn").asString();
        return service.createJobQueue(json("""
                {"jobQueueName":"%s","priority":1,"tags":%s,
                 "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]}
                """.formatted(name, JacksonConfig.jsonMapper().writeValueAsString(tags), computeArn)), REGION)
                .path("jobQueueArn").asString();
    }

    @Test
    void tagResourceMergesAndUntagResourceRemovesOnEveryTaggableType() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String computeArn = service.createComputeEnvironment(json("""
                {"computeEnvironmentName":"tag-ce","type":"MANAGED","tags":{"team":"a"}}
                """), REGION).path("computeEnvironmentArn").asString();
        String queueArn = service.createJobQueue(json("""
                {"jobQueueName":"tag-queue","priority":1,
                 "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"%s"}]}
                """.formatted(computeArn)), REGION).path("jobQueueArn").asString();
        String definitionArn = service.registerJobDefinition(json("""
                {"jobDefinitionName":"tag-def","type":"container",
                 "containerProperties":{"image":"public.ecr.aws/example/job:latest"}}
                """), REGION).path("jobDefinitionArn").asString();

        for (String arn : List.of(computeArn, queueArn, definitionArn)) {
            service.tagResource(arn, Map.of("tier", "gold"));
            service.tagResource(arn, Map.of("env", "blue"));
            Map<String, String> tags = service.listTagsForResource(arn);
            assertEquals("gold", tags.get("tier"), arn);
            assertEquals("blue", tags.get("env"), "an earlier tag survives a later TagResource: " + arn);
            service.untagResource(arn, List.of("tier", "never-set"));
            assertEquals(Map.of("env", "blue", "team", "a").entrySet().stream()
                            .filter(e -> arn.equals(computeArn) || !"team".equals(e.getKey()))
                            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)),
                    service.listTagsForResource(arn), arn);
        }
        // The create-time tags of the compute environment were kept through the merges.
        assertEquals("a", service.listTagsForResource(computeArn).get("team"));

        AwsException unknown = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws:batch:us-east-1:000000000000:job-queue/never"));
        assertEquals("ClientException", unknown.getErrorCode());
        assertThrows(AwsException.class, () -> service.tagResource(queueArn, Map.of()));
        assertThrows(AwsException.class, () -> service.untagResource(queueArn, List.of()));
    }

    private static final String POLICY_ARN_PREFIX = "arn:aws:batch:us-east-1:000000000000:scheduling-policy/";

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"name\":\"bad name\"}|Scheduling policy name should match a valid pattern.",
            "{}|Scheduling policy name should match a valid pattern.",
            "{\"name\":\"p\",\"fairsharePolicy\":{},\"quotaSharePolicy\":{\"idleResourceAssignmentStrategy\":\"FIFO\"}}"
                    + "|A scheduling policy can have either fairsharePolicy or quotaSharePolicy, but not both.",
            "{\"name\":\"p\",\"quotaSharePolicy\":{\"idleResourceAssignmentStrategy\":\"LIFO\"}}"
                    + "|Idle resource assignment strategy must be one of [FIFO].",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDecaySeconds\":604801}}"
                    + "|Share decay seconds must be within valid range [0, 604800].",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"computeReservation\":100}}"
                    + "|Scheduling policy compute reservation must be within valid range [0, 99].",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":[{\"shareIdentifier\":\"a_b\"}]}}"
                    + "|ShareIdentifier name should match a valid pattern.",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":[{\"shareIdentifier\":\"a\",\"weightFactor\":0}]}}"
                    + "|Weight factor should be between 0.0001 and 999.9999.",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":[{\"shareIdentifier\":\"a\",\"weightFactor\":1000}]}}"
                    + "|Weight factor should be between 0.0001 and 999.9999.",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":[{\"shareIdentifier\":\"a\"},"
                    + "{\"shareIdentifier\":\"a\"}]}}|Cannot have two or more identical shareIdentifiers.",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":[{\"shareIdentifier\":\"UserA*\"},"
                    + "{\"shareIdentifier\":\"UserA1\"}]}}|Share identifier UserA1 matches another share identifier UserA*.",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":[{\"shareIdentifier\":\"UserA1\"},"
                    + "{\"shareIdentifier\":\"UserA*\"}]}}|Share identifier UserA* matches another share identifier UserA1."
    })
    void createSchedulingPolicyRefusalsUseTheEnvelope(String body, String reason) {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        assertEnvelope(reason, () -> service.createSchedulingPolicy(json(body), REGION));
    }

    @Test
    void createSchedulingPolicyRefusesMoreThan500Shares() {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        ObjectNode request = objectMapper.createObjectNode().put("name", "p");
        ArrayNode shares = request.putObject("fairsharePolicy").putArray("shareDistribution");
        for (int i = 0; i < 501; i++) {
            shares.addObject().put("shareIdentifier", "s" + i);
        }
        assertEnvelope("ShareDistribution size cannot be greater than 500.",
                () -> service.createSchedulingPolicy(request, REGION));
    }

    @Test
    void createSchedulingPolicyRefusesADuplicateNameAfterTheInputChecks() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        service.createSchedulingPolicy(json("{\"name\":\"dup\"}"), REGION);
        assertPlain("ClientException", "Object already exists", 409,
                () -> service.createSchedulingPolicy(json("{\"name\":\"dup\"}"), REGION));
        assertEnvelope("Share decay seconds must be within valid range [0, 604800].", () ->
                service.createSchedulingPolicy(json(
                        "{\"name\":\"dup\",\"fairsharePolicy\":{\"shareDecaySeconds\":-1}}"), REGION));
    }

    @Test
    void aNameOnlyPolicyIsAFairSharePolicyWithDefaults() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        ObjectNode created = service.createSchedulingPolicy(json("{\"name\":\"plain\"}"), REGION);
        assertEquals("plain", created.path("name").asString());
        assertEquals(POLICY_ARN_PREFIX + "plain", created.path("arn").asString());
        service.createSchedulingPolicy(json("{\"name\":\"empty\",\"fairsharePolicy\":{}}"), REGION);

        JsonNode described = service.describeSchedulingPolicies(json(
                "{\"arns\":[\"" + POLICY_ARN_PREFIX + "plain\",\"" + POLICY_ARN_PREFIX + "empty\"]}"));
        assertEquals(2, described.path("schedulingPolicies").size());
        for (JsonNode policy : described.path("schedulingPolicies")) {
            assertEquals(0, policy.path("fairsharePolicy").path("shareDecaySeconds").asInt(-1));
            assertEquals(0, policy.path("fairsharePolicy").path("computeReservation").asInt(-1));
            assertTrue(policy.path("fairsharePolicy").path("shareDistribution").isArray());
            assertEquals(0, policy.path("fairsharePolicy").path("shareDistribution").size());
            assertTrue(policy.path("quotaSharePolicy").isMissingNode());
            assertTrue(policy.path("tags").isObject());
            assertEquals(0, policy.path("tags").size());
        }
        assertEquals("plain", described.path("schedulingPolicies").get(0).path("name").asString());
    }

    @Test
    void describeShowsSharesWithAndWithoutWeightFactor() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createSchedulingPolicy(json("""
                {"name":"fair","tags":{"team":"a"},
                 "fairsharePolicy":{"shareDecaySeconds":3600,"computeReservation":10,
                  "shareDistribution":[{"shareIdentifier":"A","weightFactor":0.5},{"shareIdentifier":"B*"}]}}
                """), REGION).path("arn").asString();
        JsonNode policy = service.describeSchedulingPolicies(json("{\"arns\":[\"" + arn + "\"]}"))
                .path("schedulingPolicies").get(0);
        JsonNode fair = policy.path("fairsharePolicy");
        assertEquals(3600, fair.path("shareDecaySeconds").asInt());
        assertEquals(10, fair.path("computeReservation").asInt());
        assertEquals(0.5, fair.path("shareDistribution").get(0).path("weightFactor").asDouble());
        assertTrue(fair.path("shareDistribution").get(1).path("weightFactor").isMissingNode());
        assertEquals("B*", fair.path("shareDistribution").get(1).path("shareIdentifier").asString());
        assertEquals("a", policy.path("tags").path("team").asString());
        assertEquals("a", service.listTagsForResource(arn).get("team"));
    }

    @Test
    void aQuotaSharePolicyHasNoFairSharePolicyMember() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createSchedulingPolicy(json(
                "{\"name\":\"quota\",\"quotaSharePolicy\":{\"idleResourceAssignmentStrategy\":\"FIFO\"}}"), REGION)
                .path("arn").asString();
        JsonNode policy = service.describeSchedulingPolicies(json("{\"arns\":[\"" + arn + "\"]}"))
                .path("schedulingPolicies").get(0);
        assertTrue(policy.path("fairsharePolicy").isMissingNode());
        assertEquals("FIFO", policy.path("quotaSharePolicy").path("idleResourceAssignmentStrategy").asString());
    }

    @Test
    void describeSchedulingPoliciesRefusals() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = POLICY_ARN_PREFIX + "x";
        assertEnvelope("Arns should not be empty", () -> service.describeSchedulingPolicies(json("{}")));
        assertEnvelope("Arns should not be empty", () -> service.describeSchedulingPolicies(json("{\"arns\":[]}")));
        assertEnvelope("Only scheduling policy Arn is allowed.",
                () -> service.describeSchedulingPolicies(json("{\"arns\":[\"garbage\"]}")));
        assertEnvelope("Only scheduling policy Arn is allowed.",
                () -> service.describeSchedulingPolicies(json("{\"arns\":[\"name\"]}")));
        assertEnvelope("Scheduling policies contains duplicates.",
                () -> service.describeSchedulingPolicies(json("{\"arns\":[\"" + arn + "\",\"" + arn + "\"]}")));
        assertEquals(0, service.describeSchedulingPolicies(json("{\"arns\":[\"" + arn + "\"]}"))
                .path("schedulingPolicies").size());
    }

    @Test
    void listSchedulingPoliciesIsSortedByArnAndPaged() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        for (String name : List.of("c", "a", "b")) {
            service.createSchedulingPolicy(json("{\"name\":\"" + name + "\"}"), REGION);
        }
        JsonNode first = service.listSchedulingPolicies(json("{\"maxResults\":2}"));
        assertEquals(POLICY_ARN_PREFIX + "a", first.path("schedulingPolicies").get(0).path("arn").asString());
        assertEquals(POLICY_ARN_PREFIX + "b", first.path("schedulingPolicies").get(1).path("arn").asString());
        String token = first.path("nextToken").asString();
        JsonNode second = service.listSchedulingPolicies(json("{\"maxResults\":2,\"nextToken\":\"" + token + "\"}"));
        assertEquals(1, second.path("schedulingPolicies").size());
        assertEquals(POLICY_ARN_PREFIX + "c", second.path("schedulingPolicies").get(0).path("arn").asString());
        assertTrue(second.path("nextToken").isMissingNode());
        for (String bad : List.of("0", "101")) {
            assertEnvelope("Max Results should be greater than 1 and less than 100.",
                    () -> service.listSchedulingPolicies(json("{\"maxResults\":" + bad + "}")));
        }
    }

    @Test
    void updateSchedulingPolicyReplacesTheFairSharePolicy() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createSchedulingPolicy(json("""
                {"name":"fair","fairsharePolicy":{"shareDecaySeconds":60,"computeReservation":5,
                 "shareDistribution":[{"shareIdentifier":"A","weightFactor":2}]}}
                """), REGION).path("arn").asString();
        service.updateSchedulingPolicy(json("{\"arn\":\"" + arn + "\"}"));
        assertEquals(60, fairShare(service, arn).path("shareDecaySeconds").asInt());

        service.updateSchedulingPolicy(json("{\"arn\":\"" + arn + "\",\"fairsharePolicy\":{\"shareDecaySeconds\":7}}"));
        JsonNode fair = fairShare(service, arn);
        assertEquals(7, fair.path("shareDecaySeconds").asInt());
        assertEquals(0, fair.path("computeReservation").asInt());
        assertEquals(0, fair.path("shareDistribution").size());
    }

    @Test
    void updateSchedulingPolicyRefusals() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String fair = service.createSchedulingPolicy(json("{\"name\":\"fair\"}"), REGION).path("arn").asString();
        String quota = service.createSchedulingPolicy(json(
                "{\"name\":\"quota\",\"quotaSharePolicy\":{\"idleResourceAssignmentStrategy\":\"FIFO\"}}"), REGION)
                .path("arn").asString();
        assertEnvelope("Only scheduling policy Arn is allowed",
                () -> service.updateSchedulingPolicy(json("{\"arn\":\"fair\"}")));
        assertEnvelope("A scheduling policy can have either fairsharePolicy or quotaSharePolicy, but not both.",
                () -> service.updateSchedulingPolicy(json("{\"arn\":\"" + fair + "\",\"fairsharePolicy\":{},"
                        + "\"quotaSharePolicy\":{\"idleResourceAssignmentStrategy\":\"FIFO\"}}")));
        assertEnvelope("Share decay seconds must be within valid range [0, 604800].",
                () -> service.updateSchedulingPolicy(json("{\"arn\":\"" + fair
                        + "\",\"fairsharePolicy\":{\"shareDecaySeconds\":-1}}")));
        String missing = POLICY_ARN_PREFIX + "missing";
        assertPlain("ClientException", missing + " does not exist.", 400,
                () -> service.updateSchedulingPolicy(json("{\"arn\":\"" + missing + "\"}")));
        assertPlain("ClientException", "Cannot change scheduling policy type from fairsharePolicy to quotaSharePolicy. "
                        + "Create a new scheduling policy instead.", 400,
                () -> service.updateSchedulingPolicy(json("{\"arn\":\"" + fair
                        + "\",\"quotaSharePolicy\":{\"idleResourceAssignmentStrategy\":\"FIFO\"}}")));
        assertPlain("ClientException", "Cannot change scheduling policy type from quotaSharePolicy to fairsharePolicy. "
                        + "Create a new scheduling policy instead.", 400,
                () -> service.updateSchedulingPolicy(json("{\"arn\":\"" + quota + "\",\"fairsharePolicy\":{}}")));
    }

    @Test
    void deleteSchedulingPolicyRules() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createSchedulingPolicy(json("{\"name\":\"p\"}"), REGION).path("arn").asString();
        assertEnvelope("Only scheduling policy Arn is allowed",
                () -> service.deleteSchedulingPolicy(json("{\"arn\":\"p\"}")));
        assertEquals(0, service.deleteSchedulingPolicy(json("{\"arn\":\"" + POLICY_ARN_PREFIX + "none\"}")).size());

        service.createComputeEnvironment(json("{\"computeEnvironmentName\":\"ce\",\"type\":\"UNMANAGED\"}"), REGION);
        service.createJobQueue(json("""
                {"jobQueueName":"q","priority":1,"schedulingPolicyArn":"%s",
                 "computeEnvironmentOrder":[{"order":1,"computeEnvironment":"ce"}]}
                """.formatted(arn)), REGION);
        assertPlain("ClientException", "Cannot delete, found existing JobQueue relationship", 400,
                () -> service.deleteSchedulingPolicy(json("{\"arn\":\"" + arn + "\"}")));

        service.updateJobQueue(json("{\"jobQueue\":\"q\",\"state\":\"DISABLED\"}"));
        service.deleteJobQueue(json("{\"jobQueue\":\"q\"}"));
        service.deleteSchedulingPolicy(json("{\"arn\":\"" + arn + "\"}"));
        assertEquals(0, service.describeSchedulingPolicies(json("{\"arns\":[\"" + arn + "\"]}"))
                .path("schedulingPolicies").size());
    }

    @Test
    void aJobQueueLinksToASchedulingPolicy() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createSchedulingPolicy(json("{\"name\":\"p\"}"), REGION).path("arn").asString();
        String missing = POLICY_ARN_PREFIX + "missing";
        service.createComputeEnvironment(json("{\"computeEnvironmentName\":\"ce\",\"type\":\"UNMANAGED\"}"), REGION);
        String order = "\"computeEnvironmentOrder\":[{\"order\":1,\"computeEnvironment\":\"ce\"}]";

        assertPlain("ClientException", "SchedulingPolicy " + missing + " not found.", 400,
                () -> service.createJobQueue(json("{\"jobQueueName\":\"q\",\"priority\":1,"
                        + "\"schedulingPolicyArn\":\"" + missing + "\"," + order + "}"), REGION));
        service.createJobQueue(json("{\"jobQueueName\":\"q\",\"priority\":1,\"schedulingPolicyArn\":\"" + arn
                + "\"," + order + "}"), REGION);
        service.createJobQueue(json("{\"jobQueueName\":\"plain\",\"priority\":1," + order + "}"), REGION);

        JsonNode queues = service.describeJobQueues(json("{\"jobQueues\":[\"q\",\"plain\"]}")).path("jobQueues");
        assertEquals(arn, queues.get(0).path("schedulingPolicyArn").asString());
        assertTrue(queues.get(1).path("schedulingPolicyArn").isMissingNode());

        assertPlain("ClientException", "FIFO job queues cannot have a scheduling policy.", 400,
                () -> service.updateJobQueue(json("{\"jobQueue\":\"plain\",\"state\":\"DISABLED\",\"priority\":9,"
                        + "\"schedulingPolicyArn\":\"" + arn + "\"}")));
        JsonNode refused = service.describeJobQueues(json("{\"jobQueues\":[\"plain\"]}")).path("jobQueues").get(0);
        assertEquals("ENABLED", refused.path("state").asString());
        assertEquals(1, refused.path("priority").asInt());
        assertTrue(refused.path("schedulingPolicyArn").isMissingNode());

        String other = service.createSchedulingPolicy(json("{\"name\":\"other\"}"), REGION).path("arn").asString();
        String quota = service.createSchedulingPolicy(json("{\"name\":\"quota\","
                + "\"quotaSharePolicy\":{\"idleResourceAssignmentStrategy\":\"FIFO\"}}"), REGION).path("arn").asString();
        assertPlain("ClientException", "SchedulingPolicy " + missing + " not found.", 400,
                () -> service.updateJobQueue(json("{\"jobQueue\":\"q\",\"priority\":9,\"schedulingPolicyArn\":\""
                        + missing + "\"}")));
        assertPlain("ClientException", "Only scheduling policy Arn is allowed.", 400,
                () -> service.updateJobQueue(json("{\"jobQueue\":\"q\",\"schedulingPolicyArn\":\"\"}")));
        assertPlain("ClientException", "Cannot change from fairshare to quota management scheduling policy.", 400,
                () -> service.updateJobQueue(json("{\"jobQueue\":\"q\",\"schedulingPolicyArn\":\"" + quota + "\"}")));
        assertEquals(1, service.describeJobQueues(json("{\"jobQueues\":[\"q\"]}"))
                .path("jobQueues").get(0).path("priority").asInt());
        service.updateJobQueue(json("{\"jobQueue\":\"q\",\"schedulingPolicyArn\":\"" + other + "\"}"));
        assertEquals(other, service.describeJobQueues(json("{\"jobQueues\":[\"q\"]}"))
                .path("jobQueues").get(0).path("schedulingPolicyArn").asString());

        assertPlain("ClientException", "Only scheduling policy Arn can be allowed.", 400,
                () -> service.createJobQueue(json("{\"jobQueueName\":\"empty\",\"priority\":1,"
                        + "\"schedulingPolicyArn\":\"\"," + order + "}"), REGION));
        assertPlain("ClientException", "Quota Management feature is only supported for SageMaker Training job queues.", 400,
                () -> service.createJobQueue(json("{\"jobQueueName\":\"quotaq\",\"priority\":1,"
                        + "\"schedulingPolicyArn\":\"" + quota + "\"," + order + "}"), REGION));
    }

    @Test
    void schedulingPolicyTagsFollowTheTagActions() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createSchedulingPolicy(json("{\"name\":\"p\"}"), REGION).path("arn").asString();
        service.tagResource(arn, Map.of("k", "v"));
        assertEquals(Map.of("k", "v"), service.listTagsForResource(arn));
        service.untagResource(arn, List.of("k"));
        assertTrue(service.listTagsForResource(arn).isEmpty());

        String missing = POLICY_ARN_PREFIX + "missing";
        assertPlain("NotFoundException", "Resource was not found", 404, () -> service.listTagsForResource(missing));
        assertPlain("NotFoundException", "Resource was not found", 404,
                () -> service.tagResource(missing, Map.of("k", "v")));
        assertPlain("NotFoundException", "Resource was not found", 404,
                () -> service.untagResource(missing, List.of("k")));
    }

    private JsonNode fairShare(BatchService service, String arn) throws Exception {
        return service.describeSchedulingPolicies(json("{\"arns\":[\"" + arn + "\"]}"))
                .path("schedulingPolicies").get(0).path("fairsharePolicy");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDecaySeconds\":\"abc\"}}",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDecaySeconds\":1.5}}",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDecaySeconds\":true}}",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"computeReservation\":\"x\"}}",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":\"x\"}}",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":{\"a\":1}}}",
            "{\"name\":\"p\",\"fairsharePolicy\":{\"shareDistribution\":[\"A\"]}}",
            "{\"name\":\"p\",\"fairsharePolicy\":\"x\"}",
            "{\"name\":\"bad name\",\"fairsharePolicy\":\"x\"}"})
    void aSchedulingPolicyMemberOfTheWrongTypeFailsBeforeAnyCheck(String request) {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());

        assertPlain("ClientException", "An error occurred during JSON parsing", 400,
                () -> service.createSchedulingPolicy(json(request), REGION));
    }

    @Test
    void numericTextAndNumbersAreReadAsTheMembersTypes() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        String arn = service.createSchedulingPolicy(json("{\"name\":5,\"fairsharePolicy\":{\"shareDecaySeconds\":\"60\","
                + "\"shareDistribution\":[{\"shareIdentifier\":7,\"weightFactor\":\"0.5\"}]}}"), REGION)
                .path("arn").asString();

        assertEquals(POLICY_ARN_PREFIX + "5", arn);
        JsonNode fairshare = fairShare(service, arn);
        assertEquals(60, fairshare.path("shareDecaySeconds").asInt());
        assertEquals("7", fairshare.at("/shareDistribution/0/shareIdentifier").asString());
        assertEquals(0.5, fairshare.at("/shareDistribution/0/weightFactor").asDouble());
        assertEquals(1, service.listSchedulingPolicies(json("{\"maxResults\":\"1\"}"))
                .path("schedulingPolicies").size());
        assertPlain("ClientException", "An error occurred during JSON parsing", 400,
                () -> service.listSchedulingPolicies(json("{\"maxResults\":\"abc\"}")));
        assertPlain("ClientException", "An error occurred during JSON parsing", 400,
                () -> service.describeSchedulingPolicies(json("{\"arns\":\"x\"}")));
        assertPlain("ClientException", "An error occurred during JSON parsing", 400,
                () -> service.updateSchedulingPolicy(json("{\"arn\":\"" + arn
                        + "\",\"fairsharePolicy\":{\"shareDecaySeconds\":\"abc\"}}")));
    }

    @Test
    void describeTakesAtMostOneHundredArns() throws Exception {
        BatchService service = immediateService(new InMemoryStorage<String, BatchJob>());
        StringBuilder arns = new StringBuilder();
        for (int i = 0; i < 101; i++) {
            arns.append(i == 0 ? "" : ",").append('"').append(POLICY_ARN_PREFIX).append('p').append(i).append('"');
        }
        String hundred = arns.substring(0, arns.lastIndexOf(","));

        assertEquals(0, service.describeSchedulingPolicies(json("{\"arns\":[" + hundred + "]}"))
                .path("schedulingPolicies").size());
        assertEnvelope("Number of scheduling policies should be between 1 and 100.",
                () -> service.describeSchedulingPolicies(json("{\"arns\":[" + arns + "]}")));
    }

    private void assertEnvelope(String reason, Executable executable) {
        AwsException e = assertThrows(AwsException.class, executable);
        assertEquals("ClientException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertTrue(Pattern.matches("Error executing request, Exception : " + Pattern.quote(reason)
                + ", RequestId: [0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", e.getMessage()),
                e.getMessage());
    }

    private void assertPlain(String code, String message, int status, Executable executable) {
        AwsException e = assertThrows(AwsException.class, executable);
        assertEquals(code, e.getErrorCode());
        assertEquals(message, e.getMessage());
        assertEquals(status, e.getHttpStatus());
    }

    private BatchService dockerService(BatchDockerRunner runner) {
        return service("docker", new InMemoryStorage<String, BatchJob>(), runner);
    }

    private BatchService service(String runnerMode, StorageBackend<String, BatchJob> jobStore,
                                 BatchDockerRunner runner) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.BatchServiceConfig batch = mock(EmulatorConfig.BatchServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.batch()).thenReturn(batch);
        when(batch.runnerMode()).thenReturn(runnerMode);

        return new BatchService(
                new InMemoryStorage<String, BatchJobDefinition>(),
                new InMemoryStorage<String, BatchJobQueue>(),
                new InMemoryStorage<String, BatchComputeEnvironment>(),
                jobStore,
                new InMemoryStorage<String, BatchSchedulingPolicy>(),
                new RegionResolver(REGION, ACCOUNT),
                config,
                objectMapper,
                runner);
    }

    private BatchService immediateService(StorageBackend<String, BatchJob> jobStore) {
        return service("immediate", jobStore, mock(BatchDockerRunner.class));
    }

    private ObjectNode describeResources(BatchService service, String resultField, ObjectNode request) {
        return switch (resultField) {
            case "computeEnvironments" -> service.describeComputeEnvironments(request);
            case "jobQueues" -> service.describeJobQueues(request);
            case "jobDefinitions" -> service.describeJobDefinitions(request);
            default -> throw new IllegalArgumentException("Unknown Batch describe result: " + resultField);
        };
    }

    private BatchJob storedJob(String jobId, BatchStatus status) {
        BatchJob job = new BatchJob();
        job.setJobId(jobId);
        job.setJobArn("arn:aws:batch:us-east-1:" + ACCOUNT + ":job/" + jobId);
        job.setJobName(jobId);
        job.setJobQueue("queue");
        job.setJobDefinition("definition");
        job.setStatus(status.name());
        job.setCreatedAt(1L);
        job.setRegion(REGION);
        job.setAccountId(ACCOUNT);
        return job;
    }

    private ObjectNode json(String body) throws Exception {
        return (ObjectNode) objectMapper.readTree(body);
    }

    private JsonNode waitForJobStatus(BatchService service, String jobId, String status) throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.putArray("jobs").add(jobId);
        for (int i = 0; i < 100; i++) {
            JsonNode job = service.describeJobs(request).path("jobs").get(0);
            if (job != null && status.equals(job.path("status").asString())) {
                return job;
            }
            Thread.sleep(10);
        }
        return null;
    }

    private JsonNode waitForJobAttemptCount(BatchService service, String jobId, int attemptCount) throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.putArray("jobs").add(jobId);
        for (int i = 0; i < 100; i++) {
            JsonNode job = service.describeJobs(request).path("jobs").get(0);
            if (job != null && job.path("attempts").size() == attemptCount) {
                return job;
            }
            Thread.sleep(10);
        }
        return null;
    }

    private static final class ReverseScanJobStorage implements StorageBackend<String, BatchJob> {
        private final LinkedHashMap<String, BatchJob> store = new LinkedHashMap<>();

        @Override
        public void put(String key, BatchJob value) {
            store.put(key, value);
        }

        @Override
        public Optional<BatchJob> get(String key) {
            return Optional.ofNullable(store.get(key));
        }

        @Override
        public void delete(String key) {
            store.remove(key);
        }

        @Override
        public List<BatchJob> scan(Predicate<String> keyFilter) {
            List<BatchJob> values = new ArrayList<>();
            store.forEach((key, value) -> {
                if (keyFilter.test(key)) {
                    values.add(value);
                }
            });
            Collections.reverse(values);
            return values;
        }

        @Override
        public Set<String> keys() {
            return Set.copyOf(store.keySet());
        }

        @Override
        public void flush() {
        }

        @Override
        public void load() {
        }

        @Override
        public void clear() {
            store.clear();
        }
    }
}
