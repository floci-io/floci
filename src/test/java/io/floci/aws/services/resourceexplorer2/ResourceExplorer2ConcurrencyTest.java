package io.floci.aws.services.resourceexplorer2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.resourceexplorer2.model.Index;
import io.floci.aws.services.resourceexplorer2.model.IndexState;
import io.floci.aws.services.resourceexplorer2.model.IndexType;
import io.floci.aws.services.resourceexplorer2.model.SearchFilter;
import io.floci.aws.services.resourceexplorer2.model.View;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** Two calls at once for one index, view or Region: the call that comes second waits for the first. */
class ResourceExplorer2ConcurrencyTest {

    private static final String REGION = "eu-west-1";
    private static final String OTHER_REGION = "eu-central-1";

    private final ParkingStore<Index> indexes = new ParkingStore<>();
    private final ParkingStore<View> views = new ParkingStore<>();
    private final InMemoryStorage<String, String> defaultViews = new InMemoryStorage<>();
    @SuppressWarnings("unchecked")
    private final ResourceExplorer2Service service = new ResourceExplorer2Service(mock(Instance.class),
            new RegionResolver("us-east-1", "000000000000"), JacksonConfig.jsonMapper(), indexes, views, defaultViews);

    private String index;
    private String view;

    @BeforeEach
    void createAnIndexWithAView() {
        index = service.createIndex(REGION, Map.of()).arn();
        view = createView("first");
    }

    @Test
    void theNextIndexWaitsForTheCleanupAndKeepsItsView() throws Exception {
        views.parkNextScan();

        assertOperationWaitsForParkedStore(views, () -> service.deleteIndex(index), () -> {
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
        views.parkNextScan();

        assertOperationWaitsForParkedStore(views, () -> service.deleteIndex(index), () -> {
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

        assertEquals("ResourceNotFoundException", indexOutcome(task.get()).at("/ErrorDetails/Code").asString());
    }

    @Test
    void aViewDeletedDuringItsUpdateStaysDeleted() throws Exception {
        views.parkNextRead();

        assertOperationWaitsForParkedStore(views, this::filterView, () -> service.deleteView(view));

        assertEquals(List.of(), viewNames());
    }

    @Test
    void aViewTaggedDuringItsUpdateKeepsBoth() throws Exception {
        views.parkNextRead();

        assertOperationWaitsForParkedStore(views, this::filterView,
                () -> service.tagResource(view, Map.of("team", "search")));

        assertEquals("service:s3", service.getView(view).filters().filterString());
        assertEquals(Map.of("team", "search"), service.listTags(view));
    }

    @Test
    void anIndexDeletedDuringTheChangeOfItsTypeStaysDeleted() throws Exception {
        indexes.parkNextRead();

        assertOperationWaitsForParkedStore(indexes,
                () -> service.updateIndexType(index, IndexType.AGGREGATOR), () -> service.deleteIndex(index));

        assertEquals(IndexState.DELETED, indexes.get(index).orElseThrow().state());
    }

    @Test
    void onlyOneOfTwoIndexesBecomesTheAggregator() throws Exception {
        String other = service.createIndex(OTHER_REGION, Map.of()).arn();
        indexes.parkNextRead();

        assertOperationWaitsForParkedStore(indexes,
                () -> service.updateIndexType(index, IndexType.AGGREGATOR),
                () -> assertConflict("You already have an AGGREGATOR index in a different AWS Region. "
                        + "Only one aggregator index is allowed per account.",
                        () -> service.updateIndexType(other, IndexType.AGGREGATOR)));

        assertEquals(IndexType.LOCAL, service.getIndex(OTHER_REGION).type());
    }

    @Test
    void aViewDeletedWhileItBecomesTheDefaultLeavesNoDefault() throws Exception {
        views.parkNextRead();

        assertOperationWaitsForParkedStore(views,
                () -> service.associateDefaultView(REGION, view), () -> service.deleteView(view));

        assertEquals(Optional.empty(), defaultViews.get(REGION));
    }

    @Test
    void anIndexDeletedDuringASetupTakesTheNewViewWithIt() throws Exception {
        indexes.parkNextScan();

        assertOperationWaitsForParkedStore(indexes, () -> setUp("second"), () -> service.deleteIndex(index));

        assertEquals(List.of(), viewNames());
        assertEquals(Optional.empty(), defaultViews.get(REGION));
    }

    @Test
    void theSecondOfTwoSetupsUsesTheIndexOfTheFirst() throws Exception {
        service.deleteIndex(index);
        AtomicReference<String> first = new AtomicReference<>();
        AtomicReference<String> second = new AtomicReference<>();
        indexes.parkNextScan();

        assertOperationWaitsForParkedStore(indexes,
                () -> first.set(setUp("one")), () -> second.set(setUp("two")));

        String created = service.getIndex(REGION).arn();
        assertEquals(created, indexOutcome(first.get()).at("/Index/Arn").asString());
        assertEquals(created, indexOutcome(second.get()).at("/Index/Arn").asString());
    }

    @Test
    void twoViewsOfARegionDoNotGetOneName() throws Exception {
        views.parkNextScan();

        assertOperationWaitsForParkedStore(views,
                () -> createView("second"),
                () -> assertConflict("A view with the name second already exists in this AWS Region.",
                        () -> createView("second")));

        assertEquals(List.of("first", "second"), viewNames());
    }

    private void assertDeletedAlready() {
        assertRefused("ValidationException", "The index " + index + " is in the DELETED state.",
                () -> service.deleteIndex(index));
    }

    private static void assertConflict(String message, Runnable call) {
        AwsException conflict = assertThrows(AwsException.class, call::run);
        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals(message, conflict.getMessage());
    }

    private void filterView() {
        service.updateView(view, new SearchFilter("service:s3"), null);
    }

    private String setUp(String viewName) {
        return service.createResourceExplorerSetup(List.of(REGION), viewName, null);
    }

    private JsonNode indexOutcome(String task) {
        return service.getResourceExplorerSetup(task, null, null).at("/Regions/0/Index");
    }

    private String createView(String name) {
        return service.createView(REGION, name, null, null, null, null).viewArn();
    }

    private List<String> viewNames() {
        return views.scan(_ -> true).stream().map(View::viewName).sorted().toList();
    }
}
