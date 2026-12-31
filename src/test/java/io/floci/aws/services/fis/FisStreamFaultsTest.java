package io.floci.aws.services.fis;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FisStreamFaultsTest {

    private static final String REGION = "us-east-1";
    private static final String ORDERS = "arn:aws:kinesis:us-east-1:000000000000:stream/orders";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final FisService fisService = mock(FisService.class);
    private final RandomGenerator random = mock(RandomGenerator.class);
    private final FisStreamFaults faults = new FisStreamFaults(config, fisService, random);

    @BeforeEach
    void setUp() {
        when(config.services().fis().enabled()).thenReturn(true);
        when(fisService.activeStreamFaults(REGION)).thenReturn(List.of(
                new FisStreamFault(FisStreamFault.Kind.THROUGHPUT_EXCEEDED, 40, Set.of(ORDERS))));
    }

    @Test
    void onlyTheShareOfCallsThePercentageSetsFails() {
        when(random.nextInt(anyInt())).thenReturn(39, 40);

        AwsException refused = assertThrows(AwsException.class, () -> check("PutRecord", ORDERS));
        assertEquals("ProvisionedThroughputExceededException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertDoesNotThrow(() -> check("PutRecord", ORDERS));
    }

    @Test
    void otherStreamsAndOperationsAreLeftAlone() {
        assertDoesNotThrow(() -> check("PutRecord", ORDERS + "-archive"));
        assertDoesNotThrow(() -> check("PutRecord", null));
        assertDoesNotThrow(() -> check("SubscribeToShard", ORDERS));
    }

    @Test
    void anExpiredIteratorActionFailsGetRecordsOnly() {
        when(fisService.activeStreamFaults(REGION)).thenReturn(List.of(
                new FisStreamFault(FisStreamFault.Kind.EXPIRED_ITERATOR, 100, Set.of(ORDERS))));

        AwsException refused = assertThrows(AwsException.class, () -> check("GetRecords", ORDERS));
        assertEquals("ExpiredIteratorException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        for (String operation : List.of("GetShardIterator", "PutRecord", "PutRecords")) {
            assertDoesNotThrow(() -> check(operation, ORDERS));
        }
        assertDoesNotThrow(() -> check("GetRecords", ORDERS + "-archive"));
    }

    @Test
    void theStreamIsNotLookedUpWhileNoFaultRuns() {
        when(fisService.activeStreamFaults(REGION)).thenReturn(List.of());

        faults.check("PutRecord", REGION, () -> fail("looked up"));
    }

    private void check(String operation, String streamArn) {
        faults.check(operation, REGION, () -> Optional.ofNullable(streamArn));
    }
}
