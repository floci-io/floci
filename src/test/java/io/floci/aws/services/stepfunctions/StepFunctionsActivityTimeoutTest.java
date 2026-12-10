package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.stepfunctions.model.Activity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class StepFunctionsActivityTimeoutTest {
    private static final String OWNER = "111111111111";
    private static final String ACTIVITY = "arn:aws:states:us-east-1:" + OWNER + ":activity:timeout";

    private final RegionResolver resolver = mock(RegionResolver.class);
    private final StepFunctionsService service = spy(new StepFunctionsService(mock(StorageFactory.class),
            resolver, mock(AslExecutor.class), JacksonConfig.jsonMapper(), mock(SfnMockLoader.class),
            mock(StepFunctionsEventPublisher.class)));

    @BeforeEach
    void setUp() {
        when(resolver.getRegion()).thenReturn("us-east-1");
        when(resolver.getAccountId()).thenReturn(OWNER);
        doReturn(mock(Activity.class)).when(service).describeActivity(ACTIVITY);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retiredActivityAttemptIsNotGivenToTheNextWorker(boolean queuedBeforeRetirement) {
        service.registerPendingToken("retired", OWNER, ACTIVITY);
        if (queuedBeforeRetirement) {
            service.enqueueActivityTask(ACTIVITY, "retired", "{}");
        }
        service.discardPendingToken("retired");
        if (!queuedBeforeRetirement) {
            service.enqueueActivityTask(ACTIVITY, "retired", "{}");
        }
        assertEquals("TaskTimedOut", assertThrows(AwsException.class,
                () -> service.sendTaskSuccess("retired", "{}")).getErrorCode());

        service.registerPendingToken("live", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "live", "{\"live\":true}");
        assertEquals("live", service.getActivityTask(ACTIVITY, "worker").getTaskToken());
    }

    @Test
    void executionTimeoutDoesNotLeaveAnUnpolledAttemptForTheNextWorker() {
        service.registerPendingToken("timed-out", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "timed-out", "{}");
        long now = service.lastTaskHeartbeatNanos("timed-out") + TimeUnit.SECONDS.toNanos(1);
        assertEquals(StepFunctionsService.TokenTimeout.EXECUTION,
                service.expirePendingToken("timed-out", now, now, Long.MAX_VALUE, 0).timeout());

        service.registerPendingToken("live", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "live", "{\"live\":true}");
        assertEquals("live", service.getActivityTask(ACTIVITY, "worker").getTaskToken());
    }
}
