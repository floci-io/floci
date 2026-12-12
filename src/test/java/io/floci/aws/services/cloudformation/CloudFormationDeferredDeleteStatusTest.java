package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class CloudFormationDeferredDeleteStatusTest {

    private static final String NAME = "deferred-delete";
    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = """
            {
              "Conditions": {
                "Skip": {
                  "Fn::Equals": ["a", "b"]
                }
              },
              "Resources": {
                "Queue": {
                  "Type": "AWS::SQS::Queue",
                  "Condition": "Skip"
                }
              }
            }
            """;

    private final CountDownLatch release = new CountDownLatch(1);
    private final S3Service s3 = mock(S3Service.class);
    private final CloudFormationEventPublisher publisher = mock(CloudFormationEventPublisher.class);
    private CloudFormationService service;
    private Future<?> create;
    private Stack stack;

    @BeforeEach
    void holdCreateAtItsFinalWrite() throws Exception {
        CountDownLatch complete = new CountDownLatch(1);
        InMemoryStorage<String, Stack> backing = spy(new InMemoryStorage<String, Stack>());
        doAnswer(call -> {
            call.callRealMethod();
            Stack stored = call.getArgument(1);
            if (complete.getCount() > 0 && "CREATE_COMPLETE".equals(stored.getStatus())) {
                complete.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS), "create was never released");
            }
            return null;
        }).when(backing).put(anyString(), any(Stack.class));
        InMemoryStorageFactory storage = new InMemoryStorageFactory("000000000000")
                .withStore("cloudformation-stacks.json", backing);
        service = CloudFormationServiceFixture.create(
                mock(CfnResourceDispatcher.class), s3, Clock.systemUTC(), storage, publisher);
        service.createChangeSet(NAME, "create", "CREATE", TEMPLATE, null, Map.of(), List.of(), Map.of(), REGION);
        create = service.executeChangeSet(NAME, "create", REGION);
        assertTrue(complete.await(10, TimeUnit.SECONDS), "create did not reach its final storage write");
        stack = service.describeStacks(NAME, REGION).getFirst();
        assertEquals("CREATE_COMPLETE", service.reportedStackStatus(stack));
    }

    @AfterEach
    void releaseCreateAndStopService() {
        release.countDown();
        service.stop();
    }

    @Test
    void deleteAcceptedAfterCreateCompleteRemainsVisibleUntilCleanup() throws Exception {
        stack.setStatusReason("Previous operation finished");
        Future<?> delete = service.deleteStackForRequest(NAME, List.of(), REGION, "delete-token");
        assertAll(
                () -> assertEquals("DELETE_IN_PROGRESS", service.stackStatus(NAME, REGION)),
                this::assertDescribeReportsDeleteWithoutPreviousReason,
                this::assertUpdateChangeSetRefused,
                this::assertPolicyChangeRefused);
        release.countDown();
        create.get(10, TimeUnit.SECONDS);
        delete.get(10, TimeUnit.SECONDS);
        assertEquals("DELETE_COMPLETE", service.reportedStackStatus(stack));
        assertNull(stack.getStatusReason());
    }

    @Test
    void changeSetRequiresParametersWhenDeferredDeleteFailsDuringPreview() {
        doThrow(new IllegalStateException("delete event failed")).when(publisher)
                .stackStatusChanged(eq(stack), anyString(), eq("DELETE_COMPLETE"), isNull());
        Future<?> delete = service.deleteStackForRequest(NAME, List.of(), REGION, "delete-token");
        String template = """
                Parameters:
                  Required: {Type: String}
                Resources:
                  Fn::Transform:
                    Name: AWS::Include
                    Parameters: {Location: 's3://templates/resources.json'}
                """;
        when(s3.getObject("templates", "resources.json")).thenAnswer(call -> {
            assertEquals("DELETE_IN_PROGRESS", service.reportedStackStatus(stack));
            release.countDown();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> delete.get(10, TimeUnit.SECONDS));
            assertEquals("delete event failed", failure.getCause().getMessage());
            assertEquals("DELETE_FAILED", service.reportedStackStatus(stack));
            String resources = """
                    {
                      "Queue": {
                        "Type": "AWS::SQS::Queue"
                      }
                    }
                    """;
            return new S3Object("templates", "resources.json", resources.getBytes(StandardCharsets.UTF_8),
                    "application/json");
        });

        AwsException error = assertThrows(AwsException.class, () -> service.createChangeSetForRequest(
                NAME, "invalid-update", "UPDATE", template, null, Map.of(), List.of(), List.of(), Map.of(), REGION));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Parameters: [Required] must have values", error.getMessage());
        assertFalse(stack.getChangeSets().containsKey("invalid-update"));
    }

    private void assertDescribeReportsDeleteWithoutPreviousReason() {
        CloudFormationQueryHandler handler = new CloudFormationQueryHandler(service, null, null, null);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("StackName", stack.getStackId());
        try (Response response = handler.handle("DescribeStacks", params, REGION)) {
            assertEquals(200, response.getStatus());
            String xml = (String) response.getEntity();
            assertEquals(List.of("DELETE_IN_PROGRESS"), XmlParser.extractAll(xml, "StackStatus"));
            assertEquals(List.of(), XmlParser.extractAll(xml, "StackStatusReason"));
        }
    }

    private void assertUpdateChangeSetRefused() {
        AwsException failure = assertThrows(AwsException.class, () -> service.createChangeSetForRequest(
                NAME, "late-update", "UPDATE", TEMPLATE, null,
                Map.of(), List.of(), List.of(), Map.of(), REGION));
        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Stack:" + stack.getStackId() + " is in DELETE_IN_PROGRESS state and can not be updated.",
                failure.getMessage());
    }

    private void assertPolicyChangeRefused() {
        String policy = """
                {"Statement":[{"Effect":"Deny","Action":"Update:*","Principal":"*","Resource":"*"}]}
                """;
        AwsException failure = assertThrows(AwsException.class,
                () -> service.setStackPolicy(NAME, policy, null, REGION));
        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("SetStackPolicy cannot be called when stack is in the DELETE_IN_PROGRESS state",
                failure.getMessage());
    }
}
