package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.describeStackResource;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.missingStackResourceMessage;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CloudFormationParallelCreateServiceTest {

    private static final String REGION = "us-west-2";
    private static final String STACK = "parallel";
    private static final String PAIR = """
            Resources:
              First:
                Type: AWS::Lambda::Function
                Properties: {Description: hold}
              Second:
                Type: AWS::Lambda::Function
                Properties: {Description: hold}
            """;

    private final LambdaService lambda = mock(LambdaService.class);
    private final CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(
            CfnProvisionerFixture.builder().lambda(lambda).s3(s3).logs(logs)
                    .waitConditionSignals(new WaitConditionSignals()).build(),
            s3, Clock.systemUTC(), new InMemoryStorageFactory("000000000000"));
    private final List<String> deleted = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch failed = new CountDownLatch(1);

    @AfterEach
    void stop() {
        release.countDown();
        service.stop();
    }

    @Test
    void aDependentStartsAsSoonAsItsReferencesAreReadyWhileOtherWorkIsBlocked() throws Exception {
        Future<?> create = start("""
                Conditions:
                  Skip: !Equals [one, two]
                Resources:
                  Slow:
                    Type: AWS::Lambda::Function
                    Properties: {Description: hold}
                  Skipped:
                    Type: AWS::Lambda::Function
                    Condition: Skip
                  Fast:
                    Type: AWS::Lambda::Function
                    Properties: {FunctionName: ready}
                  Consumer:
                    Type: AWS::Lambda::Function
                    Properties:
                      Description: !Sub '${Fast}:${Fast.Arn}'
                  Last:
                    Type: AWS::Lambda::Function
                    DependsOn: Consumer
                    Properties: {Description: hold}
                """, 2);
        Stack stack = stack(STACK);
        assertFalse(stack.getResources().containsKey("Skipped"));
        assertEquals("CREATE_COMPLETE", stack.getResources().get("Consumer").getStatus());
        assertEquals("CREATE_IN_PROGRESS", stack.getResources().get("Slow").getStatus());
        String expected = "ready:" + stack.getResources().get("Fast").getAttributes().get("Arn");
        verify(lambda).createFunction(eq(REGION), argThat(request -> expected.equals(request.get("Description"))));
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        assertEquals("CREATE_COMPLETE", stack.getStatus());
    }

    @Test
    void describeStackResourceRefusesAResourceTheRunningCreateHasNotStarted() throws Exception {
        Future<?> create = start("""
                Resources:
                  Slow:
                    Type: AWS::Lambda::Function
                    Properties: {Description: hold}
                  Later:
                    Type: AWS::Lambda::Function
                    DependsOn: Slow
                """, 1);
        try (Response started = describeStackResource(service, STACK, "Slow", REGION);
                Response unstarted = describeStackResource(service, STACK, "Later", REGION)) {
            assertEquals("CREATE_IN_PROGRESS",
                    XmlParser.extractFirst((String) started.getEntity(), "ResourceStatus", null));
            assertError(unstarted, "ValidationError", missingStackResourceMessage("Later", STACK));
        }
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        try (Response created = describeStackResource(service, STACK, "Later", REGION)) {
            assertEquals(200, created.getStatus());
        }
    }

    @Test
    void literalPermissionWaitsForTheEarlierFunctionWhileAnotherFunctionRunsAhead() throws Exception {
        Future<?> create = start("""
                Resources:
                  Slow:
                    Type: AWS::Lambda::Function
                    Properties: {FunctionName: producer, Description: hold}
                  Grant:
                    Type: AWS::Lambda::Permission
                    Properties: {FunctionName: producer, Action: 'lambda:InvokeFunction', Principal: events.amazonaws.com}
                  Other:
                    Type: AWS::Lambda::Function
                """, 1);
        Stack stack = stack(STACK);
        await().atMost(10, TimeUnit.SECONDS).until(() -> events(stack).contains("Other:CREATE_COMPLETE"));
        assertFalse(stack.resourcesSnapshot().containsKey("Grant"));
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        assertEquals("CREATE_COMPLETE", stack.getStatus());
        verify(lambda).addPermission(eq(REGION), eq("producer"), isNull(), anyMap());
    }

    @Test
    void serialResourcesKeepTheirOrderWhileIndependentFunctionsRunAndWaitStartsLast() throws Exception {
        CountDownLatch logging = new CountDownLatch(1);
        doAnswer(call -> {
            logging.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(logs).createLogGroup(eq("first"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
        Future<?> create = start("""
                Resources:
                  Wait: {Type: AWS::CloudFormation::WaitCondition}
                  First:
                    Type: AWS::Logs::LogGroup
                    Properties: {LogGroupName: first}
                  Second:
                    Type: AWS::Logs::LogGroup
                    Properties: {LogGroupName: second}
                  Function:
                    Type: AWS::Lambda::Function
                    Properties: {Description: hold}
                """, 1);
        assertTrue(logging.await(10, TimeUnit.SECONDS));
        Stack stack = stack(STACK);
        assertEquals(List.of("First", "Function"), List.copyOf(stack.resourcesSnapshot().keySet()));
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        assertEquals("CREATE_COMPLETE", stack.getStatus());
        List<String> events = events(stack);
        assertTrue(events.indexOf("First:CREATE_COMPLETE") < events.indexOf("Second:CREATE_IN_PROGRESS"), events::toString);
        assertTrue(events.indexOf("Second:CREATE_COMPLETE") < events.indexOf("Wait:CREATE_IN_PROGRESS"), events::toString);
        assertTrue(events.indexOf("Function:CREATE_COMPLETE") < events.indexOf("Wait:CREATE_IN_PROGRESS"), events::toString);
    }

    @Test
    void failureDrainsRunningCreatesAndRollsBackInReverseDependencyOrder() throws Exception {
        Future<?> create = start("""
                Resources:
                  Root:
                    Type: AWS::Lambda::Function
                  Bad:
                    Type: AWS::Lambda::Function
                    DependsOn: Root
                    Properties: {Description: fail}
                  Slow:
                    Type: AWS::Lambda::Function
                    DependsOn: Root
                    Properties: {Description: hold}
                  Never:
                    Type: AWS::Lambda::Function
                    DependsOn: Slow
                """, 1);
        assertTrue(failed.await(10, TimeUnit.SECONDS));
        await().atMost(10, TimeUnit.SECONDS).until(() -> events(stack(STACK)).contains("Bad:CREATE_FAILED"));
        assertFalse(create.isDone());
        assertTrue(deleted.isEmpty());
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        Stack stack = stack(STACK);
        assertEquals("ROLLBACK_COMPLETE", stack.getStatus());
        assertEquals("bad package", CloudFormationService.failureCause(stack));
        assertFalse(stack.getResources().containsKey("Never"));
        assertEquals(List.of(stack.getResources().get("Slow").getPhysicalId(),
                stack.getResources().get("Root").getPhysicalId()), deleted);
    }

    @Test
    void deleteDuringCreateDrainsFourWorkersWithoutStartingTheFifth() throws Exception {
        Future<?> create = start(PAIR + """
                  Third:
                    Type: AWS::Lambda::Function
                    Properties: {Description: hold}
                  Fourth:
                    Type: AWS::Lambda::Function
                    Properties: {Description: hold}
                  Fifth:
                    Type: AWS::Lambda::Function
                """, 4);
        Stack stack = stack(STACK);
        Future<?> delete = service.deleteStackForRequest(STACK, List.of(), REGION, "delete");
        assertEquals("DELETE_IN_PROGRESS", service.reportedStackStatus(stack));
        assertFalse(delete.isDone());
        assertTrue(deleted.isEmpty());
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        delete.get(10, TimeUnit.SECONDS);
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        verify(lambda, times(4)).createFunction(eq(REGION), anyMap());
        assertEquals(4, deleted.size());
    }

    @Test
    void simultaneousFailuresAreAllNamedAndTheFirstIsTheCause() throws Exception {
        Future<?> create = start("""
                Resources:
                  First:
                    Type: AWS::Lambda::Function
                    Properties: {Description: fail}
                  Second:
                    Type: AWS::Lambda::Function
                    Properties: {Description: failAgain}
                """, 0);
        create.get(10, TimeUnit.SECONDS);
        Stack stack = stack(STACK);
        assertEquals("ROLLBACK_COMPLETE", stack.getStatus());
        List<String> failures = events(stack).stream().filter(e -> e.endsWith(":CREATE_FAILED"))
                .map(e -> e.substring(0, e.indexOf(':'))).toList();
        assertEquals(2, failures.size());
        assertTrue(stack.getStatusReason().contains("[" + String.join(", ", failures) + "]"), stack.getStatusReason());
        assertEquals(stack.getResources().get(failures.getFirst()).getStatusReason(),
                CloudFormationService.failureCause(stack));
        assertEquals(2, stack.getResources().size());
    }

    @Test
    void shutdownInterruptsRunningCreates() throws Exception {
        Future<?> create = start(PAIR, 2);
        service.stop();
        create.get(5, TimeUnit.SECONDS);
    }

    @Test
    void aCreateRefusedDuringShutdownStillRollsBackTheRunningOnes() throws Exception {
        CountDownLatch last = new CountDownLatch(1);
        Future<?> create = start("""
                Resources:
                  First:
                    Type: AWS::Lambda::Function
                    Properties: {Description: finish}
                  Second:
                    Type: AWS::Lambda::Function
                    Properties: {Description: finishLast}
                  Refused:
                    Type: AWS::Lambda::Function
                    DependsOn: First
                """, 2, last);
        service.stop();
        release.countDown();
        await().atMost(10, TimeUnit.SECONDS).until(() -> events(stack(STACK)).contains("Refused:CREATE_IN_PROGRESS"));
        last.countDown();
        create.get(10, TimeUnit.SECONDS);
        Stack stack = stack(STACK);
        assertEquals("ROLLBACK_COMPLETE", stack.getStatus());
        assertEquals(2, deleted.size());
    }

    @Test
    void nestedCreateOverlapsFunctionsAndReturnsItsOutputs() throws Exception {
        String child = PAIR + """
                Outputs:
                  Name: {Value: !Ref First}
                """;
        when(s3.getObject("templates", "child.yaml")).thenReturn(new S3Object("templates", "child.yaml",
                child.getBytes(StandardCharsets.UTF_8), "application/yaml"));
        Future<?> create = start("""
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/child.yaml'}
                Outputs:
                  Result: {Value: !GetAtt Child.Outputs.Name}
                """, 2);
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        assertEquals("CREATE_COMPLETE", stack(STACK).getStatus());
        assertEquals(stack(STACK + "-Child").getResources().get("First").getPhysicalId(),
                stack(STACK).getOutputs().get("Result"));
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (true) {
            try {
                assertTrue(latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS), "never released");
                return;
            } catch (InterruptedException ignored) {
                // A create that finishes although shutdown interrupted it.
            }
        }
    }

    private Future<?> start(String template, int held) throws Exception {
        return start(template, held, release);
    }

    private Future<?> start(String template, int held, CountDownLatch last) throws Exception {
        CountDownLatch entered = new CountDownLatch(held);
        CountDownLatch failures = new CountDownLatch(template.contains("failAgain") ? 2 : 1);
        when(lambda.createFunction(eq(REGION), anyMap())).thenAnswer(call -> {
            Map<String, Object> request = call.getArgument(1);
            if ("fail".equals(request.get("Description"))) {
                failures.countDown();
                assertTrue(failures.await(10, TimeUnit.SECONDS));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                failed.countDown();
                throw new AwsException("InvalidParameterValueException", "bad package", 400);
            }
            if ("failAgain".equals(request.get("Description"))) {
                failures.countDown();
                assertTrue(failures.await(10, TimeUnit.SECONDS));
                throw new AwsException("InvalidParameterValueException", "second failure", 400);
            }
            if ("hold".equals(request.get("Description"))) {
                entered.countDown();
                assertTrue(release.await(15, TimeUnit.SECONDS), "worker was never released");
            }
            if ("finish".equals(request.get("Description")) || "finishLast".equals(request.get("Description"))) {
                entered.countDown();
                awaitIgnoringInterrupts("finish".equals(request.get("Description")) ? release : last);
            }
            LambdaFunction function = new LambdaFunction();
            function.setFunctionName((String) request.get("FunctionName"));
            function.setFunctionArn("arn:aws:lambda:us-west-2:000000000000:function:" + function.getFunctionName());
            return function;
        });
        doAnswer(call -> deleted.add(call.getArgument(1))).when(lambda).deleteFunction(eq(REGION), anyString());
        service.createChangeSet(STACK, "create", "CREATE", template, null, Map.of(), List.of(), Map.of(), REGION);
        Future<?> create = service.executeChangeSet(STACK, "create", REGION);
        assertTrue(entered.await(10, TimeUnit.SECONDS), "independent functions did not overlap");
        return create;
    }

    private Stack stack(String name) {
        return service.describeStacks(name, REGION).getFirst();
    }

    private List<String> events(Stack stack) {
        return stack.eventsSnapshot().stream()
                .filter(event -> !STACK.equals(event.getLogicalResourceId()))
                .map(event -> event.getLogicalResourceId() + ":" + event.getResourceStatus()).toList();
    }
}
