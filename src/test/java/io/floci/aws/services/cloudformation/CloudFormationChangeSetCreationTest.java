package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloudFormationChangeSetCreationTest {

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
