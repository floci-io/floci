package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * A created stack has its template once CreateStack answers, as on AWS, though its creation waits for a free operation
 * thread: GetTemplate and GetTemplateSummary read it while every thread runs another stack's creation.
 */
class CloudFormationTemplateOnCreateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String INCLUDE_BUCKET = "cfn-snippets";
    private static final String INCLUDE_SNIPPET = "{\"Included\":{\"Type\":\"AWS::SQS::Queue\"}}";
    private static final String HELD = "{\"Resources\":{\"Held\":{\"Type\":\"AWS::SNS::Topic\",\"Properties\":{}}}}";
    private static final String QUEUED =
            "{\"Resources\":{\"Queued\":{\"Type\":\"AWS::SQS::Queue\",\"Properties\":{}}}}";
    private static final String SAM_QUEUED = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Items:
                Type: AWS::Serverless::SimpleTable
            """;

    @Test
    void aStackWaitingForAnOperationThreadHasTheTemplateItWasCreatedWith() throws Exception {
        try (HeldOperations held = holdEveryOperationThread()) {
            held.track(create(held.service, "queued", QUEUED));

            assertEquals(QUEUED, held.service.getTemplate("queued", null, null, REGION).body());
            assertEquals(QUEUED, held.service.getTemplate("queued", null, "Processed", REGION).body());
            assertEquals(List.of("AWS::SQS::Queue"),
                    held.service.getTemplateSummary("queued", null, null, REGION).resourceTypes());
        }
    }

    @Test
    void aQueuedExplicitCreateChangeSetKeepsItsProcessedTemplate() throws Exception {
        try (HeldOperations held = holdEveryOperationThread()) {
            String stackName = "queued-sam";
            held.service.createChangeSetForRequest(stackName, "sam", "CREATE", SAM_QUEUED, null,
                    Map.of(), List.of(), List.of(), Map.of(), REGION);
            String processed = held.service.getTemplate(stackName, "sam", "Processed", REGION).body();
            assertTrue(processed.contains("AWS::DynamoDB::Table"), processed);
            assertFalse(processed.contains("AWS::Serverless::SimpleTable"), processed);

            held.track(held.service.executeChangeSet(stackName, "sam", REGION, ACCOUNT));

            assertEquals(processed, held.service.getTemplate(stackName, null, "Processed", REGION).body());
        }
    }

    @Test
    void aQueuedCreateStackWithSamTransformKeepsItsProcessedTemplate() throws Exception {
        try (HeldOperations held = holdEveryOperationThread()) {
            held.track(create(held.service, "queued-sam", SAM_QUEUED));

            String processed = held.service.getTemplate("queued-sam", null, "Processed", REGION).body();
            assertTrue(processed.contains("AWS::DynamoDB::Table"), processed);
            assertFalse(processed.contains("AWS::Serverless::SimpleTable"), processed);
        }
    }

    @Test
    void aQueuedCreateStackWithIncludeKeepsItsMergedTemplate() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IncludeFixture include = includeFixture("queued-queue.json");
        when(s3.getObject(INCLUDE_BUCKET, "queued-queue.json")).thenReturn(include.snippet());

        try (HeldOperations held = holdEveryOperationThread(s3)) {
            held.track(create(held.service, "queued-include", include.template()));

            String processed = held.service.getTemplate("queued-include", null, "Processed", REGION).body();
            assertTrue(processed.contains("AWS::SQS::Queue"), processed);
            assertTrue(processed.contains("Included"), processed);
            assertFalse(processed.contains("Fn::Transform"), processed);
        }
    }

    @Test
    void racingCreateStacksWithIncludeAnswerAlreadyExists() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IncludeFixture include = includeFixture("raced-queue.json");
        CountDownLatch firstInS3 = new CountDownLatch(1);
        CountDownLatch secondInS3 = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(s3.getObject(INCLUDE_BUCKET, "raced-queue.json")).thenAnswer(invocation -> {
            int call = calls.incrementAndGet();
            (call == 1 ? firstInS3 : secondInS3).countDown();
            assertTrue((call == 1 ? releaseFirst : releaseSecond).await(30, TimeUnit.SECONDS),
                    "the include read was not released");
            return include.snippet();
        });
        CloudFormationService service = CloudFormationServiceFixture.create(mock(CfnResourceDispatcher.class), s3,
                Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChangeSet> first = pool.submit(() -> service.createChangeSetForCreateStack(
                    "raced-include", "initial-create", include.template(), null, Map.of(), List.of(), List.of(),
                    Map.of(), REGION, false, null));
            assertTrue(firstInS3.await(30, TimeUnit.SECONDS), "first CreateStack did not reach its include read");
            Future<ChangeSet> second = pool.submit(() -> service.createChangeSetForCreateStack(
                    "raced-include", "initial-create", include.template(), null, Map.of(), List.of(), List.of(),
                    Map.of(), REGION, false, null));
            assertTrue(secondInS3.await(30, TimeUnit.SECONDS), "second CreateStack did not reach its include read");

            releaseFirst.countDown();
            assertNotNull(first.get(30, TimeUnit.SECONDS));
            releaseSecond.countDown();

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> second.get(30, TimeUnit.SECONDS));
            AwsException conflict = assertInstanceOf(AwsException.class, failure.getCause());
            assertEquals("AlreadyExistsException", conflict.getErrorCode());
            assertEquals("Stack [raced-include] already exists", conflict.getMessage());
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            pool.shutdownNow();
        }
    }

    private record IncludeFixture(S3Object snippet, String template) {}

    private static IncludeFixture includeFixture(String key) {
        S3Object snippet = new S3Object();
        snippet.setData(INCLUDE_SNIPPET.getBytes(StandardCharsets.UTF_8));
        String template = """
                Resources:
                  Fn::Transform:
                    Name: AWS::Include
                    Parameters:
                      Location: s3://%s/%s
                """.formatted(INCLUDE_BUCKET, key);
        return new IncludeFixture(snippet, template);
    }

    /** A service whose operation threads all run a held stack, released when the returned handle closes. */
    private static HeldOperations holdEveryOperationThread() throws Exception {
        return holdEveryOperationThread(mock(S3Service.class));
    }

    private static HeldOperations holdEveryOperationThread(S3Service s3) throws Exception {
        Semaphore provisioning = new Semaphore(0);
        CountDownLatch release = new CountDownLatch(1);
        CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class,
                withSettings().defaultAnswer(invocation -> "provision".equals(invocation.getMethod().getName())
                        ? heldResource(invocation.getArgument(0), invocation.getArgument(1), provisioning, release)
                        : RETURNS_DEFAULTS.answer(invocation)));
        CloudFormationService service = CloudFormationServiceFixture.create(dispatcher, s3, Clock.systemUTC(),
                new InMemoryStorageFactory(ACCOUNT));
        ThreadPoolExecutor pool = CloudFormationService.newOperationExecutor();
        int threads = pool.getMaximumPoolSize();
        pool.shutdown();
        List<Future<?>> runs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            runs.add(create(service, "held-" + i, HELD));
        }
        try {
            assertTrue(provisioning.tryAcquire(threads, 30, TimeUnit.SECONDS), "not every operation thread is held");
        } catch (Exception | Error e) {
            release.countDown();
            throw e;
        }
        return new HeldOperations(service, release, runs);
    }

    /** A resource created once {@code release} lets it, counted on {@code provisioning} when its creation starts. */
    private static StackResource heldResource(String logicalId, String type, Semaphore provisioning,
                                              CountDownLatch release) throws InterruptedException {
        provisioning.release();
        assertTrue(release.await(30, TimeUnit.SECONDS), "the held creations were not released");
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(type);
        resource.setPhysicalId(logicalId + "-id");
        resource.setStatus("CREATE_COMPLETE");
        return resource;
    }

    private static Future<?> create(CloudFormationService service, String stackName, String template) {
        service.createChangeSet(stackName, "create", "CREATE", template, null, Map.of(), List.of(), Map.of(), REGION,
                ACCOUNT);
        return service.executeChangeSet(stackName, "create", REGION, ACCOUNT);
    }

    private static final class HeldOperations implements AutoCloseable {
        private final CloudFormationService service;
        private final CountDownLatch release;
        private final List<Future<?>> runs;

        private HeldOperations(CloudFormationService service, CountDownLatch release, List<Future<?>> runs) {
            this.service = service;
            this.release = release;
            this.runs = runs;
        }

        private Future<?> track(Future<?> run) {
            runs.add(run);
            return run;
        }

        @Override
        public void close() throws Exception {
            release.countDown();
            for (Future<?> run : runs) {
                run.get(30, TimeUnit.SECONDS);
            }
        }
    }
}
