package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Dynamic thing group writes that race. Each test holds the first write right after it validated its
 * query and lets a competing call run against it, so an unguarded check-then-write shows every time.
 */
class IotDynamicThingGroupConcurrencyTest {

    private static final String REGION = "us-east-1";

    private final IotServiceTestSupport support = new IotServiceTestSupport(REGION, null);
    private final IotService service = support.service;
    private final IotFleetIndexingService indexing = spy(new IotFleetIndexingService(new InMemoryStorage<>(),
            support.service, mock(IotMqttBrokerService.class)));
    private final AtomicReference<Throwable> competitorFailure = new AtomicReference<>();
    private Thread competitor;

    @BeforeEach
    void enableIndexing() {
        support.fleetIndexing = indexing;
        indexing.updateIndexingConfiguration(indexingMode("REGISTRY"), REGION);
    }

    @Test
    void ofTwoUpdatesOnOneVersionOnlyOneSucceeds() throws Exception {
        service.createDynamicThingGroup("group", query(), REGION);
        raceWithTheNextValidation(() -> service.updateDynamicThingGroup("group", update(), 1L, REGION));

        service.updateDynamicThingGroup("group", update(), 1L, REGION);
        competitor.join();

        assertEquals("VersionConflictException", failureCode());
        assertEquals(2, service.describeThingGroup("group", REGION).getVersion());
    }

    @Test
    void anUpdateDoesNotBringBackAGroupDeletedMeanwhile() throws Exception {
        service.createDynamicThingGroup("group", query(), REGION);
        raceWithTheNextValidation(() -> service.deleteDynamicThingGroup("group", null, REGION));

        service.updateDynamicThingGroup("group", update(), null, REGION);
        competitor.join();

        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.describeThingGroup("group", REGION)).getErrorCode());
    }

    @Test
    void indexingCannotBeTurnedOffWhileAGroupIsBeingCreated() throws Exception {
        raceWithTheNextValidation(() -> indexing.updateIndexingConfiguration(indexingMode("OFF"), REGION));

        service.createDynamicThingGroup("group", query(), REGION);
        competitor.join();

        assertEquals("InvalidRequestException", failureCode());
        assertEquals("REGISTRY", indexing.getIndexingConfiguration(REGION).thing().thingIndexingMode());
    }

    /** Starts {@code call} once the next query validation has passed, and waits until it blocks or ends. */
    private void raceWithTheNextValidation(Runnable call) {
        AtomicBoolean raced = new AtomicBoolean();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (raced.compareAndSet(false, true)) {
                competitor = new Thread(() -> {
                    try {
                        call.run();
                    } catch (Throwable failure) {
                        competitorFailure.set(failure);
                    }
                });
                competitor.start();
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(5))
                        .until(competitor::getState, state -> state == Thread.State.BLOCKED
                                || state == Thread.State.TERMINATED);
            }
            return result;
        }).when(indexing).validateGroupQuery(any(), any(), any(), any());
    }

    private String failureCode() {
        assertNotNull(competitorFailure.get(), "the competing call succeeded");
        return ((AwsException) competitorFailure.get()).getErrorCode();
    }

    private static JsonNode query() {
        return json("{\"queryString\": \"thingName:*\"}");
    }

    private static JsonNode update() {
        return json("{\"thingGroupProperties\": {\"thingGroupDescription\": \"changed\"}}");
    }

    private static JsonNode indexingMode(String mode) {
        return json("{\"thingIndexingConfiguration\": {\"thingIndexingMode\": \"" + mode + "\"}}");
    }

    private static JsonNode json(String body) {
        return JacksonConfig.jsonMapper().readTree(body);
    }
}
