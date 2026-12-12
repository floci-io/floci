package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
            if ("CREATE_COMPLETE".equals(stack.getStatus())) {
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

            Future<?> delete = service.deleteStackForRequest(name, List.of(), region, "delete-token");
            assertEquals("DELETE_IN_PROGRESS", service.reportedStackStatus(stack));
            release.countDown();
            create.get(10, TimeUnit.SECONDS);
            delete.get(10, TimeUnit.SECONDS);
            assertEquals("DELETE_COMPLETE", service.reportedStackStatus(stack));
        } finally {
            release.countDown();
            service.stop();
        }
    }
}
