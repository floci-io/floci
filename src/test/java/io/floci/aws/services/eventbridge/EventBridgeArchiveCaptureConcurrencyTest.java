package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.*;

class EventBridgeArchiveCaptureConcurrencyTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "000000000000";
    private static final String OTHER = "111111111111";
    private final InMemoryStorage<String, EventBus> buses = new InMemoryStorage<>();
    private final InMemoryStorage<String, Archive> archives = new InMemoryStorage<>();
    private final ParkingStore<List<ArchivedEvent>> events = new ParkingStore<>();
    private final EventBridgeService service = serviceFor(OWNER);

    @Test
    void deleteWaitsForExplicitAccountCaptureBeforeRemovingArchiveAndEvents() throws Exception {
        createDefaultBusArchive(service);
        events.parkNextWrite();

        assertOperationWaitsForParkedStore(events, () -> publish("default", OWNER),
                () -> service.deleteArchive("orders", REGION));

        AwsException missing = assertThrows(AwsException.class, () -> service.describeArchive("orders", REGION));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertTrue(events.keys().isEmpty());
    }

    @Test
    void publishingToAnotherBusFinishesWhileDefaultBusCaptureIsWriting() throws Exception {
        createDefaultBusArchive(service);
        String busArn = service.createEventBus("invoices", null, null, REGION).getArn();
        service.createArchive("invoices", busArn, null, null, 0, REGION);

        whileDefaultBusCaptureIsWriting(() -> publish("invoices", OWNER));

        assertEquals(1, service.describeArchive("orders", REGION).getEventCount());
        assertEquals(1, service.describeArchive("invoices", REGION).getEventCount());
    }

    @Test
    void anotherAccountCanCaptureToAnArchiveWithTheSameName() throws Exception {
        createDefaultBusArchive(service);
        EventBridgeService otherAccount = serviceFor(OTHER);
        createDefaultBusArchive(otherAccount);

        whileDefaultBusCaptureIsWriting(() -> publish("default", OTHER));

        assertEquals(1, service.describeArchive("orders", REGION).getEventCount());
        assertEquals(1, otherAccount.describeArchive("orders", REGION).getEventCount());
    }

    private EventBridgeService serviceFor(String account) {
        InMemoryStorageFactory stores = new InMemoryStorageFactory(account)
                .withStore("eventbridge-buses.json", buses)
                .withStore("eventbridge-archives.json", archives)
                .withStore("eventbridge-archived-events.json", events);
        return new EventBridgeService(stores, null, new RegionResolver(REGION, account), JacksonConfig.jsonMapper(),
                null, null, null, new ResourceGroupsTaggingService(null, new RegionResolver(REGION, account)),
                null, null);
    }

    private static void createDefaultBusArchive(EventBridgeService owner) {
        String busArn = owner.getOrCreateDefaultBus(REGION).getArn();
        owner.createArchive("orders", busArn, null, null, 0, REGION);
    }

    private void publish(String bus, String account) {
        Map<String, Object> event = Map.of("Source", "orders", "DetailType", "OrderPlaced", "Detail", "{}",
                "EventBusName", bus);
        assertEquals(0, service.putEvents(List.of(event), REGION, account).failedCount());
    }

    private void whileDefaultBusCaptureIsWriting(Runnable otherPublish) throws Exception {
        events.parkNextWrite();
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<?> capture = workers.submit(() -> publish("default", OWNER));
            try {
                assertTrue(events.awaitParked(), "capture reached its first event write");
                workers.submit(otherPublish).get(5, TimeUnit.SECONDS);
            } finally {
                events.release();
            }
            capture.get(5, TimeUnit.SECONDS);
        }
    }
}
