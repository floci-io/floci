package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudFormationChangeSetCreationTest {

    @Test
    void updateRequiresParametersWhenStackCreationFinishesDuringPreview() {
        String name = "preview-while-creating";
        String region = "us-east-1";
        S3Service s3 = mock(S3Service.class);
        CloudFormationService service = CloudFormationServiceFixture.create(mock(CfnResourceDispatcher.class),
                s3, Clock.systemUTC(), new InMemoryStorageFactory("000000000000"));
        try {
            String createTemplate = """
                    Conditions:
                      Never: !Equals [a, b]
                    Resources:
                      Queue:
                        Type: AWS::SQS::Queue
                        Condition: Never
                    """;
            service.createChangeSetForRequest(name, "create", "CREATE", createTemplate, null, Map.of(),
                    List.of(), List.of(), Map.of(), region);
            Stack stack = service.describeStacks(name, region).getFirst();
            when(s3.getObject("templates", "resources.json")).thenAnswer(call -> {
                assertEquals("REVIEW_IN_PROGRESS", service.reportedStackStatus(stack));
                service.executeChangeSet(name, "create", region).get(10, TimeUnit.SECONDS);
                assertEquals("CREATE_COMPLETE", service.reportedStackStatus(stack));
                String resources = """
                        {"Queue": {"Type": "AWS::SQS::Queue"}}
                        """;
                return new S3Object("templates", "resources.json", resources.getBytes(StandardCharsets.UTF_8),
                        "application/json");
            });
            String updateTemplate = """
                    Parameters:
                      Required: {Type: String}
                    Resources:
                      Fn::Transform:
                        Name: AWS::Include
                        Parameters: {Location: 's3://templates/resources.json'}
                    """;

            AwsException error = assertThrows(AwsException.class, () -> service.createChangeSetForRequest(name,
                    "invalid-update", "UPDATE", updateTemplate, null, Map.of(), List.of(), List.of(), Map.of(), region));

            assertEquals("ValidationError", error.getErrorCode());
            assertEquals("Parameters: [Required] must have values", error.getMessage());
            assertFalse(stack.getChangeSets().containsKey("invalid-update"));
        } finally {
            service.stop();
        }
    }

    @Test
    void retriesWhenTheFirstStackSnapshotIsStale() {
        AtomicInteger attempts = new AtomicInteger();
        ChangeSet expected = new ChangeSet();
        ChangeSet created = CloudFormationService.createChangeSetAgainstCurrentStack("example",
                () -> attempts.incrementAndGet() == 1 ? null : expected);

        assertSame(expected, created);
        assertEquals(2, attempts.get());
    }

    @Test
    void returnsARetryableErrorAfterThreeStaleStackSnapshots() {
        AtomicInteger attempts = new AtomicInteger();
        AwsException error = assertThrows(AwsException.class, () ->
                CloudFormationService.createChangeSetAgainstCurrentStack("example",
                        () -> attempts.incrementAndGet() <= 3 ? null : new ChangeSet()));

        assertEquals("ServiceUnavailable", error.getErrorCode());
        assertEquals(503, error.getHttpStatus());
        assertEquals(3, attempts.get());
    }
}
