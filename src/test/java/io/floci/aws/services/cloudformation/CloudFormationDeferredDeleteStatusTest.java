package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

class CloudFormationDeferredDeleteStatusTest {

    @Test
    void deleteAcceptedAfterCreateCompleteRemainsVisibleUntilCleanup() throws Exception {
        String name = "deferred-delete";
        String region = "us-east-1";
        String template = """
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
        CountDownLatch complete = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InMemoryStorage<String, Stack> backing = spy(new InMemoryStorage<String, Stack>());
        doAnswer(call -> {
            call.callRealMethod();
            Stack stack = call.getArgument(1);
            if (complete.getCount() > 0 && "CREATE_COMPLETE".equals(stack.getStatus())) {
                complete.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS), "create was never released");
            }
            return null;
        }).when(backing).put(anyString(), any(Stack.class));
        InMemoryStorageFactory storage = new InMemoryStorageFactory("000000000000")
                .withStore("cloudformation-stacks.json", backing);
        CloudFormationService service = CloudFormationServiceFixture.create(
                mock(CfnResourceDispatcher.class), mock(S3Service.class), Clock.systemUTC(), storage);
        try {
            service.createChangeSet(name, "create", "CREATE", template, null, Map.of(), List.of(), Map.of(), region);
            Future<?> create = service.executeChangeSet(name, "create", region);
            assertTrue(complete.await(10, TimeUnit.SECONDS), "create did not reach its final storage write");
            Stack stack = service.describeStacks(name, region).getFirst();
            assertEquals("CREATE_COMPLETE", service.reportedStackStatus(stack));

            stack.setStatusReason("Previous operation finished");
            Future<?> delete = service.deleteStackForRequest(name, List.of(), region, "delete-token");
            assertAll(
                    () -> assertEquals("DELETE_IN_PROGRESS", service.stackStatus(name, region)),
                    () -> assertDescribeReportsDeleteWithoutPreviousReason(service, stack, region),
                    () -> assertUpdateChangeSetRefused(service, stack, region, template),
                    () -> assertPolicyChangeRefused(service, stack, region));
            release.countDown();
            create.get(10, TimeUnit.SECONDS);
            delete.get(10, TimeUnit.SECONDS);
            assertEquals("DELETE_COMPLETE", service.reportedStackStatus(stack));
            assertNull(stack.getStatusReason());
        } finally {
            release.countDown();
            service.stop();
        }
    }

    private static void assertDescribeReportsDeleteWithoutPreviousReason(
            CloudFormationService service, Stack stack, String region) {
        CloudFormationQueryHandler handler = new CloudFormationQueryHandler(service, null, null, null);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("StackName", stack.getStackId());
        try (Response response = handler.handle("DescribeStacks", params, region)) {
            assertEquals(200, response.getStatus());
            String xml = (String) response.getEntity();
            assertEquals(List.of("DELETE_IN_PROGRESS"), XmlParser.extractAll(xml, "StackStatus"));
            assertEquals(List.of(), XmlParser.extractAll(xml, "StackStatusReason"));
        }
    }

    private static void assertUpdateChangeSetRefused(
            CloudFormationService service, Stack stack, String region, String template) {
        AwsException failure = assertThrows(AwsException.class, () -> service.createChangeSetForRequest(
                stack.getStackName(), "late-update", "UPDATE", template, null,
                Map.of(), List.of(), List.of(), Map.of(), region));
        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Stack:" + stack.getStackId() + " is in DELETE_IN_PROGRESS state and can not be updated.",
                failure.getMessage());
    }

    private static void assertPolicyChangeRefused(CloudFormationService service, Stack stack, String region) {
        String policy = """
                {"Statement":[{"Effect":"Deny","Action":"Update:*","Principal":"*","Resource":"*"}]}
                """;
        AwsException failure = assertThrows(AwsException.class,
                () -> service.setStackPolicy(stack.getStackName(), policy, null, region));
        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("SetStackPolicy cannot be called when stack is in the DELETE_IN_PROGRESS state",
                failure.getMessage());
    }
}
