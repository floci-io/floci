package io.floci.aws.services.resourceexplorer2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.resourceexplorer2.model.Index;
import io.floci.aws.services.resourceexplorer2.model.View;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** DeleteIndex beside another call for the same Region: the call that comes second waits for the first. */
class ResourceExplorer2DeleteIndexConcurrencyTest {

    private static final String REGION = "eu-west-1";

    private final ParkingStore<Index> indexes = new ParkingStore<>();
    /** Read before each scan of the views, so an armed one holds DeleteIndex after it stored the index as DELETED. */
    private final ParkingStore<View> viewScans = new ParkingStore<>();
    private final InMemoryStorage<String, View> views = new InMemoryStorage<>() {
        @Override
        public List<View> scan(Predicate<String> keyFilter) {
            viewScans.get("scan");
            return super.scan(keyFilter);
        }
    };
    @SuppressWarnings("unchecked")
    private final ResourceExplorer2Service service = new ResourceExplorer2Service(mock(Instance.class),
            new RegionResolver("us-east-1", "000000000000"), JacksonConfig.jsonMapper(), indexes, views,
            new InMemoryStorage<>());

    private String index;
    private String view;

    @BeforeEach
    void createAnIndexWithAView() {
        index = service.createIndex(REGION, Map.of()).arn();
        view = createView("first");
    }

    @Test
    void theNextIndexWaitsForTheCleanupAndKeepsItsView() throws Exception {
        viewScans.parkNextRead();

        assertOperationWaitsForParkedStore(viewScans, () -> service.deleteIndex(index), () -> {
            service.createIndex(REGION, Map.of());
            createView("next");
        });

        assertDeletedAlready();
        assertEquals(List.of("next"), viewNames());
    }

    @Test
    void aSecondDeletionWaitsAndIsRefused() throws Exception {
        indexes.parkNextRead();

        assertOperationWaitsForParkedStore(indexes, () -> service.deleteIndex(index), this::assertDeletedAlready);
    }

    @Test
    void aViewDeletedMeanwhileDoesNotStopTheCleanup() throws Exception {
        createView("second");
        viewScans.parkNextRead();

        assertOperationWaitsForParkedStore(viewScans, () -> service.deleteIndex(index), () -> {
            AwsException gone = assertThrows(AwsException.class, () -> service.deleteView(view));
            assertEquals("ResourceNotFoundException", gone.getErrorCode());
        });

        assertEquals(List.of(), viewNames());
    }

    @Test
    void aSetupDeletedMeanwhileFindsNoIndex() throws Exception {
        service.deleteView(view);
        AtomicReference<String> task = new AtomicReference<>();
        indexes.parkNextRead();

        assertOperationWaitsForParkedStore(indexes, () -> service.deleteIndex(index),
                () -> task.set(service.deleteResourceExplorerSetup(false, List.of(REGION))));

        JsonNode outcome = service.getResourceExplorerSetup(task.get(), null, null).at("/Regions/0/Index");
        assertEquals("ResourceNotFoundException", outcome.at("/ErrorDetails/Code").asString());
    }

    private void assertDeletedAlready() {
        assertRefused("ValidationException", "The index " + index + " is in the DELETED state.",
                () -> service.deleteIndex(index));
    }

    private String createView(String name) {
        return service.createView(REGION, name, null, null, null, null).viewArn();
    }

    private List<String> viewNames() {
        return views.scan(_ -> true).stream().map(View::viewName).toList();
    }
}
