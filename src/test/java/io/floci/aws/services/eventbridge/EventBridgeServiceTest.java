package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.ApiDestinationState;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.ReplayState;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventBridgeServiceTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();
    private static final String DEFAULT_BUS = "arn:aws:events:us-east-1:000000000000:event-bus/default";

    private EventBridgeService service;
    private TargetDispatcher dispatcherMock;
    private StorageBackend<String, EventBus> busStore;
    private StorageBackend<String, Rule> ruleStore;
    private StorageBackend<String, Archive> archiveStore;
    private StorageBackend<String, List<ArchivedEvent>> archivedEventStore;
    private StorageBackend<String, Replay> replayStore;
    private ReplayDispatcher replayDispatcherMock;
    private Instance<EventBridgeV2Service> v2Service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        v2Service = mock(Instance.class);
        dispatcherMock = mock(TargetDispatcher.class);
        busStore = spy(new InMemoryStorage<>());
        ruleStore = spy(new InMemoryStorage<>());
        archiveStore = spy(new InMemoryStorage<>());
        archivedEventStore = new InMemoryStorage<>();
        replayStore = new InMemoryStorage<>();
        replayDispatcherMock = mock(ReplayDispatcher.class);
        service = new EventBridgeService(
                busStore,
                ruleStore,
                new InMemoryStorage<>(),
                archiveStore,
                archivedEventStore,
                replayStore,
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"),
                JacksonConfig.jsonMapper(),
                null,
                dispatcherMock,
                replayDispatcherMock,
                new ResourceGroupsTaggingService(null, new RegionResolver("us-east-1", "000000000000")),
                mock(AppSyncTargetValidator.class),
                v2Service
        );
    }

    @Test
    void cancelReplayForwardsTheStoredReplayArn() {
        Replay replay = new Replay();
        replay.setReplayName("shared");
        replay.setReplayArn("arn:aws:events:us-east-1:111111111111:replay/shared");
        replay.setState(ReplayState.RUNNING);
        replayStore.put("replay:" + REGION + ":shared", replay);
        when(replayDispatcherMock.requestCancel(replay.getReplayArn())).thenReturn(true);

        Replay cancelled = service.cancelReplay("shared", REGION);

        assertEquals(ReplayState.CANCELLING, cancelled.getState());
        verify(replayDispatcherMock).requestCancel(replay.getReplayArn());
    }

    // ──────────────────────────── Event Buses ────────────────────────────

    @Test
    void getOrCreateDefaultBus() {
        EventBus bus = service.getOrCreateDefaultBus(REGION);
        assertEquals("default", bus.getName());
        assertNotNull(bus.getArn());
    }

    @Test
    void createEventBus() {
        EventBus bus = service.createEventBus("my-bus", "A custom bus", null, REGION);
        assertEquals("my-bus", bus.getName());
        assertTrue(bus.getArn().contains("my-bus"));
    }

    @Test
    void createEventBusDuplicateThrows() {
        service.createEventBus("my-bus", null, null, REGION);
        assertThrows(AwsException.class, () ->
                service.createEventBus("my-bus", null, null, REGION));
    }

    @Test
    void tagResourceRejectsArnFromAnotherAccount() {
        EventBus bus = service.createEventBus("owned-bus", null, null, REGION);
        String foreignAccountArn = bus.getArn().replace(":000000000000:", ":111111111111:");

        AwsException error = assertThrows(AwsException.class, () ->
                service.tagResource(foreignAccountArn, Map.of("env", "test"), REGION));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertTrue(service.listTagsForResource(bus.getArn(), REGION).isEmpty());
    }

    @Test
    void tagResourceRejectsArnFromAnotherRegion() {
        EventBus bus = service.createEventBus("owned-bus", null, null, REGION);
        String foreignRegionArn = bus.getArn().replace(":us-east-1:", ":eu-west-1:");

        AwsException error = assertThrows(AwsException.class, () ->
                service.tagResource(foreignRegionArn, Map.of("env", "test"), REGION));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertTrue(service.listTagsForResource(bus.getArn(), REGION).isEmpty());
    }

    @ParameterizedTest
    @MethodSource(PartitionMatrix.NON_COMMERCIAL_CASES)
    void tagResourceAcceptsResourceArnFromRequestedPartition(PartitionMatrix.PartitionCase partitionCase) {
        String region = partitionCase.region();
        EventBus bus = service.createEventBus("partition-bus", null, null, region);

        service.tagResource(bus.getArn(), Map.of("env", "test"), region);

        assertEquals(Map.of("env", "test"), service.listTagsForResource(bus.getArn(), region));
        PartitionMatrix.assertArnIn(partitionCase, bus.getArn());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "event-bus/missing", "event-bus/", "rule/missing", "replay/missing"
    })
    void listTagsForResourceRejectsMissingOrUnsupportedResources(String resource) {
        String arn = "arn:aws:events:us-east-1:000000000000:" + resource;

        AwsException error = assertThrows(AwsException.class, () ->
                service.listTagsForResource(arn, REGION));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }

    @Test
    void listTagsForResourceRejectsArnFromAnotherAccount() {
        EventBus bus = service.createEventBus("owned-bus", null, null, REGION);
        service.tagResource(bus.getArn(), Map.of("env", "test"), REGION);
        String foreignAccountArn = bus.getArn().replace(":000000000000:", ":111111111111:");

        AwsException error = assertThrows(AwsException.class, () ->
                service.listTagsForResource(foreignAccountArn, REGION));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }

    @Test
    void tagOperationsPersistBusAndRuleTagsThroughTheSharedLookupAndRefuseAnArchive() {
        EventBus bus = service.createEventBus("tagged-bus", null, null, REGION);
        Rule defaultRule = service.putRule("tagged-rule", null, null, "rate(1 minute)",
                RuleState.ENABLED, null, null, null, REGION);
        Rule customRule = service.putRule("tagged-rule", bus.getName(), null, "rate(1 minute)",
                RuleState.ENABLED, null, null, null, REGION);
        Archive archive = service.createArchive("tagged-archive", bus.getArn(), null, null, 0, REGION);
        Mockito.clearInvocations(busStore, ruleStore, archiveStore);

        for (String arn : List.of(bus.getArn(), defaultRule.getArn(), customRule.getArn())) {
            service.tagResource(arn, Map.of("owner", arn, "remove", "value"), REGION);
            assertEquals(Map.of("owner", arn, "remove", "value"), service.listTagsForResource(arn, REGION));
            service.untagResource(arn, List.of("remove"), REGION);
            assertEquals(Map.of("owner", arn), service.listTagsForResource(arn, REGION));
        }

        verify(busStore, Mockito.times(2)).put(anyString(), any());
        verify(ruleStore, Mockito.times(4)).put(anyString(), any());
        // AWS does not tag archives: the operations are refused, and nothing is stored.
        for (Runnable tagOperation : List.<Runnable>of(
                () -> service.tagResource(archive.getArchiveArn(), Map.of("owner", "x"), REGION),
                () -> service.untagResource(archive.getArchiveArn(), List.of("owner"), REGION),
                () -> service.listTagsForResource(archive.getArchiveArn(), REGION))) {
            AwsException refused = assertThrows(AwsException.class, tagOperation::run);
            assertEquals("UnknownOperationException", refused.getErrorCode());
        }
        verify(archiveStore, never()).put(anyString(), any());
        Mockito.clearInvocations(busStore, ruleStore, archiveStore);
        for (String arn : List.of(bus.getArn(), defaultRule.getArn(), customRule.getArn())) {
            Map<String, String> snapshot = service.storedTags(arn);
            assertEquals(Map.of("owner", arn), snapshot);
            snapshot.clear();
            assertEquals(Map.of("owner", arn), service.listTagsForResource(arn, REGION));
            assertTrue(service.storedTags(arn.replace(":000000000000:", ":111111111111:")).isEmpty());
        }
        assertTrue(service.storedTags(archive.getArchiveArn()).isEmpty());
        verify(busStore, never()).put(anyString(), any());
        verify(ruleStore, never()).put(anyString(), any());
        verify(archiveStore, never()).put(anyString(), any());
    }

    /**
     * AWS does not tag archives: the tag operations on an archive ARN, existing or not, answer 400
     * UnknownOperationException "Operation is disabled in this region.", on the service and on the wire.
     */
    @Test
    void archiveTagOperationsAreRefusedAsEventBridgeAnswersWhetherOrNotTheArchiveExists() throws Exception {
        EventBus bus = service.createEventBus("archive-tags", null, null, REGION);
        String existing = service.createArchive("guarded", bus.getArn(), null, null, 0, REGION).getArchiveArn();
        String missing = existing.replace("archive/guarded", "archive/missing");
        EventBridgeHandler handler = new EventBridgeHandler(service, JacksonConfig.jsonMapper());

        for (String arn : List.of(existing, missing)) {
            for (Executable tagOperation : List.<Executable>of(
                    () -> service.tagResource(arn, Map.of("a", "b"), REGION),
                    () -> service.untagResource(arn, List.of("a"), REGION),
                    () -> service.listTagsForResource(arn, REGION))) {
                assertArchiveTagsRefused(assertThrows(AwsException.class, tagOperation));
            }
            for (String action : List.of("TagResource", "UntagResource", "ListTagsForResource")) {
                try (Response response = handler.handle(action, JacksonConfig.jsonMapper().readTree(
                        "{\"ResourceARN\":\"" + arn + "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}],"
                                + "\"TagKeys\":[\"a\"]}"), REGION)) {
                    assertEquals(400, response.getStatus(), action);
                    assertTrue(String.valueOf(response.getEntity()).contains("UnknownOperationException"), action);
                    assertTrue(String.valueOf(response.getEntity()).contains("Operation is disabled in this region."),
                            action);
                }
            }
        }
        assertTrue(service.storedTags(existing).isEmpty());
    }

    /** CreateArchive with a non-empty Tags list gets the same answer and creates nothing; an empty list is accepted. */
    @Test
    void createArchiveRefusesATagListAndAcceptsAnEmptyOne() throws Exception {
        String source = service.createEventBus("archive-create-tags", null, null, REGION).getArn();
        EventBridgeHandler handler = new EventBridgeHandler(service, JacksonConfig.jsonMapper());

        try (Response response = handler.handle("CreateArchive", JacksonConfig.jsonMapper().readTree(
                "{\"ArchiveName\":\"tagged\",\"EventSourceArn\":\"" + source
                        + "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}]}"), REGION)) {
            assertEquals(400, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("UnknownOperationException"));
        }
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.describeArchive("tagged", REGION)).getErrorCode());

        try (Response response = handler.handle("CreateArchive", JacksonConfig.jsonMapper().readTree(
                "{\"ArchiveName\":\"untagged\",\"EventSourceArn\":\"" + source + "\",\"Tags\":[]}"), REGION)) {
            assertEquals(200, response.getStatus());
            assertTrue(((JsonNode) response.getEntity()).has("ArchiveArn"));
        }
    }

    private static void assertArchiveTagsRefused(AwsException error) {
        assertEquals("UnknownOperationException", error.getErrorCode());
        assertEquals("Operation is disabled in this region.", error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void iamTagLookupDoesNotCreateTheDefaultBusButListingStillDoes() {
        assertTrue(service.storedTags(DEFAULT_BUS).isEmpty());
        assertTrue(busStore.isEmpty());
        verify(busStore, never()).put(anyString(), any());

        assertTrue(service.listTagsForResource(DEFAULT_BUS, REGION).isEmpty());
        assertFalse(busStore.isEmpty());
    }

    @Test
    void createEventBusBlankNameThrows() {
        assertThrows(AwsException.class, () ->
                service.createEventBus("", null, null, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "contains/slash", "contains space", "contains*star"})
    void createEventBusRejectsInvalidCustomNames(String name) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.createEventBus(name, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void createEventBusRejectsLongNameAndDescription() {
        assertThrows(AwsException.class, () ->
                service.createEventBus("n".repeat(257), null, null, REGION));
        assertThrows(AwsException.class, () ->
                service.createEventBus("valid-name", "d".repeat(513), null, REGION));
    }

    @Test
    void createPartnerEventBusTakesItsEventSourceName() {
        String name = "aws.partner/example.com/123/orders";
        EventBus bus = service.createEventBus(name, name, "Partner bus", null, REGION);

        assertEquals(name, bus.getName());
        assertTrue(bus.getArn().endsWith(":event-bus/" + name));
        assertEquals(bus.getArn(), service.describeEventBus(name, REGION).getArn());
        assertEquals(name, service.describeEventBus(bus.getArn(), REGION).getName());
    }

    @Test
    void createPartnerEventBusRejectsANameOtherThanItsEventSourceName() {
        AwsException error = assertThrows(AwsException.class, () ->
                service.createEventBus("aws.partner/example.com/a", "aws.partner/example.com/b",
                        null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws.partner/example.com", "partner/example.com/x", "aws.partner/example.com/x y"})
    void createPartnerEventBusRejectsAnInvalidEventSourceName(String name) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.createEventBus(name, name, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().contains("Value '" + name + "' at 'eventSourceName' failed to "
                + "satisfy constraint: Member must satisfy regular expression pattern: "
                + "aws\\.partner(/[\\.\\-_A-Za-z0-9]+){2,}"), error.getMessage());
    }

    @Test
    void createPartnerEventBusRequiresAName() {
        AwsException error = assertThrows(AwsException.class, () ->
                service.createEventBus(null, "aws.partner/example.com/orders", null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'name' failed to satisfy constraint: "
                + "Member must not be null", error.getMessage());
    }

    @Test
    void putPermissionNamingNeitherAPolicyNorAnActionIsRefusedLeavingThePolicyAlone() {
        service.createEventBus("orders", null, null, REGION);
        service.putPermission("orders", "events:PutEvents", "111122223333", "keep", null, null, REGION);
        String before = service.describeEventBus("orders", REGION).getPolicy();

        AwsException error = assertThrows(AwsException.class, () ->
                service.putPermission("orders", null, "111122223333", "other", null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("Parameter(s) Action must be specified.", error.getMessage());
        assertEquals(before, service.describeEventBus("orders", REGION).getPolicy());
    }

    @Test
    void putPermissionOnALongPartnerBusNameReportsOnlyThePattern() {
        String name = "aws.partner/example.com/" + "o".repeat(200);
        service.createEventBus(name, name, null, null, REGION);

        AwsException error = assertThrows(AwsException.class, () ->
                service.putPermission(name, "events:PutEvents", "111122223333", "allow", null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value '" + name + "' at 'eventBusName' failed to satisfy "
                + "constraint: Member must satisfy regular expression pattern: [\\.\\-_A-Za-z0-9]+",
                error.getMessage());
    }

    @Test
    void putPermissionOnAPartnerBusNameBeyondTheModeledLengthReportsBothConstraints() {
        String name = "aws.partner/example.com/" + "o".repeat(240);

        AwsException error = assertThrows(AwsException.class, () ->
                service.putPermission(name, "events:PutEvents", "111122223333", "allow", null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().startsWith("2 validation errors detected: "), error.getMessage());
        assertTrue(error.getMessage().contains("at 'eventBusName' failed to satisfy constraint: "
                + "Member must have length less than or equal to 256"), error.getMessage());
    }

    @Test
    void putEventsOnAPartnerBusByArnReachesTheRuleOnIt() {
        String name = "aws.partner/example.com/123/orders";
        EventBus bus = service.createEventBus(name, name, null, null, REGION);
        Rule rule = service.putRule("partner-rule", name, "{\"source\":[\"example.com\"]}", null,
                RuleState.ENABLED, null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets("partner-rule", bus.getArn(), List.of(target), REGION);

        service.putEvents(List.of(Map.of("EventBusName", bus.getArn(), "Source", "example.com",
                "DetailType", "Order", "Detail", "{}")), REGION);

        assertTrue(rule.getArn().endsWith(":rule/" + name + "/partner-rule"));
        verify(dispatcherMock).dispatch(eq(rule.getArn()), eq(target), anyString(), eq(REGION), any());
    }

    @Test
    void nestedPartnerBusesKeepTheirRulesApart() {
        String parent = "aws.partner/example.com/orders";
        String child = parent + "/eu";
        service.createEventBus(parent, parent, null, null, REGION);
        service.createEventBus(child, child, null, null, REGION);
        service.putRule("child-rule", child, "{\"source\":[\"example.com\"]}", null,
                RuleState.ENABLED, null, null, null, REGION);

        assertTrue(service.listRules(parent, null, REGION).isEmpty());
        assertEquals(1, service.listRules(child, null, REGION).size());
        assertDoesNotThrow(() -> service.deleteEventBus(parent, REGION));
    }

    @Test
    void putEventsOnAParentPartnerBusDoesNotFireTheNestedBusRules() {
        String parent = "aws.partner/example.com/orders";
        String child = parent + "/eu";
        service.createEventBus(parent, parent, null, null, REGION);
        service.createEventBus(child, child, null, null, REGION);
        service.putRule("child-rule", child, "{\"source\":[\"example.com\"]}", null,
                RuleState.ENABLED, null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets("child-rule", child, List.of(target), REGION);

        service.putEvents(List.of(Map.of("EventBusName", parent, "Source", "example.com",
                "DetailType", "Order", "Detail", "{}")), REGION);

        verify(dispatcherMock, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void ruleOnAPartnerBusIsTaggableByItsArn() {
        String name = "aws.partner/example.com/123/orders";
        service.createEventBus(name, name, null, null, REGION);
        Rule rule = service.putRule("partner-rule", name, "{\"source\":[\"example.com\"]}", null,
                RuleState.ENABLED, null, null, null, REGION);

        service.tagResource(rule.getArn(), Map.of("team", "orders"), REGION);

        assertEquals(Map.of("team", "orders"), service.listTagsForResource(rule.getArn(), REGION));
    }

    @Test
    void deletePartnerEventBusByArn() {
        String name = "aws.partner/example.com/123/orders";
        EventBus bus = service.createEventBus(name, name, null, null, REGION);

        service.deleteEventBus(bus.getArn(), REGION);

        assertThrows(AwsException.class, () -> service.describeEventBus(name, REGION));
    }

    @Test
    void updateEventBusRejectsLongDescription() {
        service.createEventBus("my-bus", null, null, REGION);
        assertThrows(AwsException.class, () ->
                service.updateEventBus(
                        "my-bus", "d".repeat(513), null, null, null, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "contains space", "contains*star"})
    void updateEventBusRejectsInvalidExplicitNames(String name) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.updateEventBus(name, "description", null, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void updateEventBusRejectsLongExplicitName() {
        AwsException error = assertThrows(AwsException.class, () ->
                service.updateEventBus(
                        "n".repeat(257), "description", null, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void deleteEventBus() {
        service.createEventBus("my-bus", null, null, REGION);
        service.deleteEventBus("my-bus", REGION);
        assertDoesNotThrow(() -> service.deleteEventBus("my-bus", REGION));

        assertThrows(AwsException.class, () ->
                service.describeEventBus("my-bus", REGION));
    }

    @Test
    void deleteDefaultBusThrows() {
        assertThrows(AwsException.class, () ->
                service.deleteEventBus("default", REGION));
    }

    @Test
    void deleteMissingEventBusIsIdempotent() {
        assertDoesNotThrow(() -> service.deleteEventBus("missing-bus", REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"contains space", "contains*star"})
    void deleteEventBusRejectsInvalidNames(String name) {
        AwsException error = assertThrows(
                AwsException.class, () -> service.deleteEventBus(name, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void deleteEventBusRejectsLongName() {
        AwsException error = assertThrows(
                AwsException.class, () -> service.deleteEventBus("n".repeat(257), REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void deleteEventBusWithRulesThrows() {
        service.createEventBus("my-bus", null, null, REGION);
        service.putRule("rule-1", "my-bus", null, "rate(1 minute)", RuleState.ENABLED, null, null, null, REGION);

        assertThrows(AwsException.class, () ->
                service.deleteEventBus("my-bus", REGION));
    }

    @Test
    void deleteEventBusWithALegacySlashNamedRuleThrows() {
        service.createEventBus("my-bus", null, null, REGION);
        Rule legacy = new Rule();
        legacy.setName("team/rule-1");
        legacy.setEventBusName("my-bus");
        ruleStore.put("rule:" + REGION + ":my-bus/team/rule-1", legacy);

        assertThrows(AwsException.class, () ->
                service.deleteEventBus("my-bus", REGION));
    }

    @Test
    void listEventBuses() {
        service.createEventBus("bus-a", null, null, REGION);
        service.createEventBus("bus-b", null, null, REGION);

        List<EventBus> buses = service.listEventBuses(null, REGION);
        // default + bus-a + bus-b
        assertEquals(3, buses.size());
    }

    @Test
    void listEventBusesWithPrefix() {
        service.createEventBus("prod-orders", null, null, REGION);
        service.createEventBus("prod-payments", null, null, REGION);
        service.createEventBus("dev-orders", null, null, REGION);

        List<EventBus> result = service.listEventBuses("prod-", REGION);
        assertEquals(2, result.size());
    }

    @Test
    void listEventBusesPagesEachBusExactlyOnceInNameOrder() {
        for (String name : List.of("page-c", "page-a", "page-b", "other")) {
            service.createEventBus(name, null, null, REGION);
        }

        PaginatedResult<EventBus> first = service.listEventBuses("page-", 2, null, REGION);
        assertEquals(List.of("page-a", "page-b"), first.items().stream().map(EventBus::getName).toList());
        assertNotNull(first.nextToken());

        PaginatedResult<EventBus> second = service.listEventBuses("page-", 2, first.nextToken(), REGION);
        assertEquals(List.of("page-c"), second.items().stream().map(EventBus::getName).toList());
        assertNull(second.nextToken());
    }

    @Test
    void listEventBusesRejectsATokenMintedForAnotherNamePrefix() {
        for (String name : List.of("orders-a", "orders-b", "payments-a", "payments-b")) {
            service.createEventBus(name, null, null, REGION);
        }
        String token = service.listEventBuses("orders-", 1, null, REGION).nextToken();

        AwsException ex = assertThrows(AwsException.class,
                () -> service.listEventBuses("payments-", 1, token, REGION));
        assertEquals("InvalidToken", ex.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101})
    void listEventBusesRejectsOutOfRangeLimit(int limit) {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.listEventBuses(null, limit, null, REGION));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    // ──────────────────────────── Archives ────────────────────────────

    @Test
    void publishingToAnArchiveDeletedAfterTheScanLeavesItDeleted() {
        service.createArchive("orders", DEFAULT_BUS, null, null, 0, REGION);
        afterArchiveScan(() -> service.deleteArchive("orders", REGION));

        publishOrderOnDefaultBus();

        AwsException missing = assertThrows(AwsException.class, () -> service.describeArchive("orders", REGION));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertTrue(archivedEventStore.keys().isEmpty());
    }

    @Test
    void publishingOnTheOldBusSkipsASameNamedReplacementArchive() {
        String replacementBus = service.createEventBus("replacement", null, null, REGION).getArn();
        service.createArchive("orders", DEFAULT_BUS, null, null, 0, REGION);
        afterArchiveScan(() -> {
            service.deleteArchive("orders", REGION);
            service.createArchive("orders", replacementBus, null, null, 0, REGION);
        });

        publishOrderOnDefaultBus();

        Archive replacement = service.describeArchive("orders", REGION);
        assertEquals(replacementBus, replacement.getEventSourceArn());
        assertEquals(0, replacement.getEventCount());
        assertTrue(archivedEventStore.keys().isEmpty());
    }

    private void afterArchiveScan(Runnable action) {
        Mockito.doAnswer(invocation -> {
            Object candidates = invocation.callRealMethod();
            action.run();
            return candidates;
        }).when(archiveStore).scan(any());
    }

    private void publishOrderOnDefaultBus() {
        Map<String, Object> event = Map.of("Source", "orders", "DetailType", "OrderPlaced", "Detail", "{}");
        assertEquals(0, service.putEvents(List.of(event), REGION).failedCount());
    }

    @Test
    void createArchiveAcceptsTheDefaultBusAndAnExistingCustomBus() {
        String custom = service.createEventBus("orders", null, null, REGION).getArn();

        assertEquals("arn:aws:events:us-east-1:000000000000:event-bus/default", service.createArchive(
                "on-default", "arn:aws:events:us-east-1:000000000000:event-bus/default", null, null, 0, REGION)
                .getEventSourceArn());
        assertEquals(custom, service.createArchive("on-custom", custom, null, null, 0, REGION)
                .getEventSourceArn());
    }

    @Test
    void archiveLengthBoundsCountSupplementaryCharactersOnce() {
        String scalar = "\uD83D\uDE00";
        String pattern = "{\"detail\":[\"" + scalar.repeat(4081) + "\"]}";
        assertDoesNotThrow(() -> service.createArchive(
                "unicode-archive", DEFAULT_BUS, scalar.repeat(512), pattern, 0, REGION));
        assertThrows(AwsException.class, () -> service.createArchive(
                "long-description", DEFAULT_BUS, scalar.repeat(513), null, 0, REGION));
        assertThrows(AwsException.class, () -> service.createArchive(
                "long-pattern", DEFAULT_BUS, null, pattern + " ", 0, REGION));
    }

    /** The messages AWS returns; the account is checked before the region. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "arn:aws:events:us-east-1:000000000000:event-bus/missing|ResourceNotFoundException|"
                    + "Event bus missing does not exist.",
            "arn:aws:events:eu-west-1:000000000000:event-bus/default|ValidationException|"
                    + "Parameter EventSourceArn is not valid. Reason: Creating cross-region archive is not permitted.",
            "arn:aws:events:us-east-1:111111111111:event-bus/default|AccessDeniedException|"
                    + "Archive event source arn:aws:events:us-east-1:111111111111:event-bus/default "
                    + "does not belong to account 000000000000.",
            "arn:aws:events:eu-west-1:111111111111:event-bus/missing|AccessDeniedException|"
                    + "Archive event source arn:aws:events:eu-west-1:111111111111:event-bus/missing "
                    + "does not belong to account 000000000000."
    })
    void createArchiveRejectsASourceThatIsNotAnExistingBusOfThisAccountAndRegion(
            String sourceArn, String code, String message) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.createArchive("orders-archive", sourceArn, null, null, 0, REGION));

        assertEquals(code, error.getErrorCode());
        assertEquals(message, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.listArchives(null, null, null, REGION).isEmpty());
    }

    /** One out-of-range field each, with the message AWS returns for it. */
    static Stream<Arguments> outOfRangeArchiveFields() {
        String description = "d".repeat(513);
        String pattern = patternOfLength(4097);
        return Stream.of(
                Arguments.of(null, null, -1, "1 validation error detected: Value '-1' at 'retentionDays' "
                        + "failed to satisfy constraint: Member must have value greater than or equal to 0"),
                Arguments.of(description, null, 0, "1 validation error detected: Value '" + description
                        + "' at 'description' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 512"),
                Arguments.of(null, pattern, 0, "1 validation error detected: Value '" + pattern
                        + "' at 'eventPattern' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 4096"));
    }

    @ParameterizedTest
    @MethodSource("outOfRangeArchiveFields")
    void createArchiveRejectsAnOutOfRangeField(String description, String pattern, int retention, String message) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.createArchive("orders-archive", DEFAULT_BUS, description, pattern, retention, REGION));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(message, error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.listArchives(null, null, null, REGION).isEmpty());
    }

    @ParameterizedTest
    @MethodSource("outOfRangeArchiveFields")
    void updateArchiveRejectsAnOutOfRangeFieldBeforeLookingTheArchiveUp(
            String description, String pattern, int retention, String message) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.updateArchive("missing-archive", description, pattern, retention, REGION));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(message, error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void createArchiveReportsEveryViolationInAwsOrderBeforeCheckingTheSource() {
        String description = "d".repeat(513);
        String pattern = patternOfLength(4097);

        AwsException error = assertThrows(AwsException.class, () -> service.createArchive("orders-archive",
                "arn:aws:events:us-east-1:000000000000:event-bus/missing", description, pattern, -1, REGION));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("3 validation errors detected: "
                + "Value '-1' at 'retentionDays' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 0; "
                + "Value '" + description + "' at 'description' failed to satisfy constraint: "
                + "Member must have length less than or equal to 512; "
                + "Value '" + pattern + "' at 'eventPattern' failed to satisfy constraint: "
                + "Member must have length less than or equal to 4096", error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void archiveFieldsAtTheirLimitsAreAccepted() {
        String description = "d".repeat(512);
        String pattern = patternOfLength(4096);

        service.createArchive("orders-archive", DEFAULT_BUS, description, pattern, 0, REGION);
        service.updateArchive("orders-archive", description, pattern, 0, REGION);

        Archive archive = service.describeArchive("orders-archive", REGION);
        assertEquals(description, archive.getDescription());
        assertEquals(pattern, archive.getEventPattern());
        assertEquals(0, archive.getRetentionDays());
    }

    private static String patternOfLength(int length) {
        String pattern = "{\"source\":[\"" + "a".repeat(length - 15) + "\"]}";
        assertEquals(length, pattern.length());
        return pattern;
    }

    // ──────────────────────────── Rules ────────────────────────────

    @Test
    void putRule() {
        Rule rule = service.putRule("my-rule", null,
                "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                "A test rule", null, null, REGION);

        assertEquals("my-rule", rule.getName());
        assertEquals(RuleState.ENABLED, rule.getState());
        assertNotNull(rule.getArn());
    }

    @Test
    void putRuleIsIdempotent() {
        service.putRule("my-rule", null, null, "rate(5 minutes)", RuleState.ENABLED,
                null, null, null, REGION);
        service.putRule("my-rule", null, null, "rate(10 minutes)", RuleState.ENABLED,
                null, null, null, REGION);

        List<Rule> rules = service.listRules(null, null, REGION);
        assertEquals(1, rules.size());
        assertEquals("rate(10 minutes)", rules.getFirst().getScheduleExpression());
    }

    @ParameterizedTest
    @ValueSource(strings = {"rate(1 minutes)", "rate(2 minute)", "rate(1 hours)",
            "rate(2 hour)", "rate(1 days)", "rate(2 day)"})
    void putRuleRejectsMismatchedRateUnits(String expression) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.putRule("invalid-rate", null, null, expression, RuleState.ENABLED,
                        null, null, null, REGION));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("Parameter ScheduleExpression is not valid.", error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.listRules(null, null, REGION).isEmpty());
    }

    @Test
    void putRuleForNonExistentBusThrows() {
        assertThrows(AwsException.class, () ->
                service.putRule("rule", "missing-bus", "{\"source\":[\"my.app\"]}", null, null,
                        null, null, null, REGION));
    }

    @ParameterizedTest
    @NullAndEmptySource
    void putRuleWithoutPatternOrScheduleThrowsValidation(String missing) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.putRule("rule", null, missing, missing, RuleState.ENABLED, null, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("Parameter(s) EventPattern or ScheduleExpression must be specified.", error.getMessage());
        assertTrue(service.listRules(null, null, REGION).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a/b", "rule name", "rule:1"})
    void putRuleRejectsANameOutsideThePattern(String name) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.putRule(name, null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                        null, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("1 validation error detected: Value '" + name + "' at 'name' failed to satisfy "
                + "constraint: Member must satisfy regular expression pattern: [\\.\\-_A-Za-z0-9]+",
                error.getMessage());
        assertTrue(service.listRules(null, null, REGION).isEmpty());
    }

    @Test
    void putRuleRejectsANameLongerThan64Characters() {
        AwsException error = assertThrows(AwsException.class, () ->
                service.putRule("r".repeat(65), null, "{\"source\":[\"my.app\"]}", null,
                        RuleState.ENABLED, null, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().endsWith("Member must have length less than or equal to 64"));
        assertDoesNotThrow(() -> service.putRule("r".repeat(64), null, "{\"source\":[\"my.app\"]}",
                null, RuleState.ENABLED, null, null, null, REGION));
    }

    @Test
    void putRuleRequiresAName() {
        AwsException error = assertThrows(AwsException.class, () ->
                service.putRule(null, null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                        null, null, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'name' failed to satisfy constraint: "
                + "Member must not be null", error.getMessage());
    }

    @Test
    void aRuleNameCannotReachIntoANestedPartnerBus() {
        String parent = "aws.partner/example.com/orders";
        service.createEventBus(parent, parent, null, null, REGION);
        service.createEventBus(parent + "/eu", parent + "/eu", null, null, REGION);

        assertThrows(AwsException.class, () -> service.putRule("eu/child-rule", parent,
                "{\"source\":[\"example.com\"]}", null, RuleState.ENABLED, null, null, null, REGION));
        assertTrue(service.listRules(parent + "/eu", null, REGION).isEmpty());
    }

    @Test
    void ruleAndTargetOperationsRejectANameOutsideThePattern() {
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);

        assertRuleNameRejected(() -> service.deleteRule("a/b", null, REGION), "name");
        assertRuleNameRejected(() -> service.describeRule("a/b", null, REGION), "name");
        assertRuleNameRejected(() -> service.enableRule("a/b", null, REGION), "name");
        assertRuleNameRejected(() -> service.disableRule("a/b", null, REGION), "name");
        assertRuleNameRejected(() -> service.putTargets("a/b", null, List.of(target), REGION), "rule");
        assertRuleNameRejected(() -> service.removeTargets("a/b", null, List.of("t1"), REGION), "rule");
        assertRuleNameRejected(() -> service.listTargetsByRule("a/b", null, REGION), "rule");
    }

    private static void assertRuleNameRejected(Executable call) {
        AwsException error = assertThrows(AwsException.class, call);
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    private static void assertRuleNameRejected(Executable call, String member) {
        AwsException error = assertThrows(AwsException.class, call);
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("1 validation error detected: Value 'a/b' at '" + member + "' failed to satisfy "
                + "constraint: Member must satisfy regular expression pattern: [\\.\\-_A-Za-z0-9]+",
                error.getMessage());
    }

    @Test
    void aRuleOperationCannotReachIntoANestedPartnerBus() {
        String parent = "aws.partner/example.com/orders";
        service.createEventBus(parent, parent, null, null, REGION);
        service.createEventBus(parent + "/eu", parent + "/eu", null, null, REGION);
        service.putRule("child-rule", parent + "/eu", "{\"source\":[\"example.com\"]}", null,
                RuleState.ENABLED, null, null, null, REGION);

        assertRuleNameRejected(() -> service.deleteRule("eu/child-rule", parent, REGION));
        assertEquals(1, service.listRules(parent + "/eu", null, REGION).size());
    }

    @Test
    void aLegacySlashNamedRuleStaysRemovableByItsExactName() {
        Rule legacy = new Rule();
        legacy.setName("team/rule-1");
        legacy.setArn("arn:aws:events:us-east-1:000000000000:rule/team/rule-1");
        legacy.setEventBusName("default");
        legacy.setState(RuleState.ENABLED);
        ruleStore.put("rule:" + REGION + ":default/team/rule-1", legacy);

        assertTrue(service.listTargetsByRule("team/rule-1", null, REGION).isEmpty());
        service.deleteRule("team/rule-1", null, REGION);

        assertTrue(ruleStore.get("rule:" + REGION + ":default/team/rule-1").isEmpty());
        AwsException error = assertThrows(AwsException.class,
                () -> service.describeRule("team/rule-1", null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @ParameterizedTest
    @MethodSource("legacyRuleNamesOutsideThePattern")
    void aLegacyRuleNamedOutsideThePatternStaysManageableByItsExactName(String name) {
        Rule legacy = new Rule();
        legacy.setName(name);
        legacy.setArn("arn:aws:events:us-east-1:000000000000:rule/" + name);
        legacy.setEventBusName("default");
        legacy.setState(RuleState.ENABLED);
        ruleStore.put("rule:" + REGION + ":default/" + name, legacy);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets(name, null, List.of(target), REGION);

        assertEquals(1, service.listTargetsByRule(name, null, REGION).size());
        assertEquals(1, service.removeTargets(name, null, List.of("t1"), REGION).successfulCount());
        service.disableRule(name, null, REGION);
        assertEquals(RuleState.DISABLED, ruleStore.get("rule:" + REGION + ":default/" + name).orElseThrow().getState());
        service.deleteRule(name, null, REGION);

        assertTrue(ruleStore.get("rule:" + REGION + ":default/" + name).isEmpty());
    }

    static Stream<String> legacyRuleNamesOutsideThePattern() {
        return Stream.of("r".repeat(65), "team rule");
    }

    @Test
    void ruleExistsLooksUpAnInvalidNameWithoutRejectingIt() {
        Rule legacy = new Rule();
        legacy.setName("team/rule-1");
        legacy.setEventBusName("default");
        legacy.setState(RuleState.ENABLED);
        ruleStore.put("rule:" + REGION + ":default/team/rule-1", legacy);

        assertTrue(service.ruleExists("team/rule-1", null, REGION));
        assertFalse(service.ruleExists("team/rule-2", null, REGION));
    }

    @Test
    void aLegacySlashNamedRuleOnACustomBusIsTaggableByItsArn() {
        service.createEventBus("foo", null, null, REGION);
        String arn = "arn:aws:events:us-east-1:000000000000:rule/foo/team/r1";
        Rule legacy = new Rule();
        legacy.setName("team/r1");
        legacy.setArn(arn);
        legacy.setEventBusName("foo");
        legacy.setState(RuleState.ENABLED);
        ruleStore.put("rule:" + REGION + ":foo/team/r1", legacy);

        service.tagResource(arn, Map.of("team", "orders", "env", "test"), REGION);
        service.untagResource(arn, List.of("env"), REGION);

        assertEquals(Map.of("team", "orders"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void aLegacySlashNamedRuleOnACustomBusStaysManageableByItsExactName() {
        service.createEventBus("foo", null, null, REGION);
        Rule legacy = new Rule();
        legacy.setName("team/r1");
        legacy.setArn("arn:aws:events:us-east-1:000000000000:rule/foo/team/r1");
        legacy.setEventBusName("foo");
        legacy.setState(RuleState.ENABLED);
        ruleStore.put("rule:" + REGION + ":foo/team/r1", legacy);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);

        service.putTargets("team/r1", "foo", List.of(target), REGION);
        assertEquals(1, service.listTargetsByRule("team/r1", "foo", REGION).size());
        service.disableRule("team/r1", "foo", REGION);
        assertEquals(RuleState.DISABLED, service.describeRule("team/r1", "foo", REGION).getState());
        service.enableRule("team/r1", "foo", REGION);
        assertEquals(1, service.removeTargets("team/r1", "foo", List.of("t1"), REGION).successfulCount());
        service.deleteRule("team/r1", "foo", REGION);

        assertTrue(ruleStore.get("rule:" + REGION + ":foo/team/r1").isEmpty());
        assertDoesNotThrow(() -> service.deleteEventBus("foo", REGION));
    }

    @Test
    void aPartnerBusDoesNotTakeOverALegacyRuleStoredUnderTheSameKey() {
        String partner = "aws.partner/example.com/orders";
        service.createEventBus("aws.partner", null, null, REGION);
        Rule legacy = new Rule();
        legacy.setName("example.com/orders/r1");
        legacy.setArn("arn:aws:events:us-east-1:000000000000:rule/aws.partner/example.com/orders/r1");
        legacy.setEventBusName("aws.partner");
        legacy.setEventPattern("{\"source\":[\"example.com\"]}");
        legacy.setState(RuleState.ENABLED);
        ruleStore.put("rule:" + REGION + ":" + partner + "/r1", legacy);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets("example.com/orders/r1", "aws.partner", List.of(target), REGION);
        service.createEventBus(partner, partner, null, null, REGION);

        assertTrue(service.listRules(partner, null, REGION).isEmpty());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeRule("r1", partner, REGION)).getErrorCode());
        assertEquals(0, service.removeTargets("r1", partner, List.of("t1"), REGION).successfulCount());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.putRule("r1", partner, "{\"source\":[\"example.com\"]}", null,
                        RuleState.ENABLED, null, null, null, REGION)).getErrorCode());
        service.putEvents(List.of(Map.of("EventBusName", partner, "Source", "example.com",
                "DetailType", "Order", "Detail", "{}")), REGION);

        verify(dispatcherMock, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
        assertEquals("aws.partner", service.describeRule("example.com/orders/r1", "aws.partner", REGION)
                .getEventBusName());
        assertEquals(1, service.listTargetsByRule("example.com/orders/r1", "aws.partner", REGION).size());
    }

    @Test
    void aSlashNamedRuleStoredForAnotherBusIsRejected() {
        service.createEventBus("foo", null, null, REGION);
        Rule nested = new Rule();
        nested.setName("b");
        nested.setArn("arn:aws:events:us-east-1:000000000000:rule/foo/a/b");
        nested.setEventBusName("foo/a");
        nested.setState(RuleState.ENABLED);
        ruleStore.put("rule:" + REGION + ":foo/a/b", nested);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);

        assertRuleNameRejected(() -> service.describeRule("a/b", "foo", REGION), "name");
        assertRuleNameRejected(() -> service.deleteRule("a/b", "foo", REGION), "name");
        assertRuleNameRejected(() -> service.enableRule("a/b", "foo", REGION), "name");
        assertRuleNameRejected(() -> service.disableRule("a/b", "foo", REGION), "name");
        assertRuleNameRejected(() -> service.putTargets("a/b", "foo", List.of(target), REGION), "rule");
        assertRuleNameRejected(() -> service.removeTargets("a/b", "foo", List.of("t1"), REGION), "rule");
        assertRuleNameRejected(() -> service.listTargetsByRule("a/b", "foo", REGION), "rule");
        assertTrue(ruleStore.get("rule:" + REGION + ":foo/a/b").isPresent());
    }

    @Test
    void deleteRuleIsIdempotent() {
        service.putRule("my-rule", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);
        service.deleteRule("my-rule", null, REGION);
        assertDoesNotThrow(() -> service.deleteRule("my-rule", null, REGION));

        assertTrue(service.listRules(null, null, REGION).isEmpty());
    }

    @Test
    void deleteRuleForMissingCustomBusThrowsResourceNotFound() {
        AwsException error = assertThrows(AwsException.class, () ->
                service.deleteRule("missing-rule", "missing-bus", REGION));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void deleteRuleWithTargetsThrows() {
        service.putRule("my-rule", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:us-east-1:000000000000:my-queue");
        service.putTargets("my-rule", null, List.of(target), REGION);

        assertThrows(AwsException.class, () ->
                service.deleteRule("my-rule", null, REGION));
    }

    @Test
    void enableAndDisableRule() {
        service.putRule("my-rule", null, null, "rate(1 minute)", RuleState.DISABLED,
                null, null, null, REGION);

        service.enableRule("my-rule", null, REGION);
        assertEquals(RuleState.ENABLED, service.describeRule("my-rule", null, REGION).getState());

        service.disableRule("my-rule", null, REGION);
        assertEquals(RuleState.DISABLED, service.describeRule("my-rule", null, REGION).getState());
    }

    @Test
    void listRulesWithPrefix() {
        service.putRule("prod-rule-1", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);
        service.putRule("prod-rule-2", null, null, "rate(5 minutes)", RuleState.ENABLED,
                null, null, null, REGION);
        service.putRule("dev-rule-1", null, null, "rate(1 hour)", RuleState.ENABLED,
                null, null, null, REGION);

        List<Rule> result = service.listRules(null, "prod-", REGION);
        assertEquals(2, result.size());
    }

    @Test
    void listRulesPagesEachRuleExactlyOnceInNameOrder() {
        for (String name : List.of("page-c", "page-a", "page-d", "page-b", "other")) {
            service.putRule(name, null, null, "rate(1 minute)", RuleState.ENABLED,
                    null, null, null, REGION);
        }

        List<String> seen = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            PaginatedResult<Rule> page = service.listRules(null, "page-", 1, token, REGION);
            assertEquals(1, page.items().size());
            seen.add(page.items().get(0).getName());
            token = page.nextToken();
            pages++;
        } while (token != null);

        assertEquals(List.of("page-a", "page-b", "page-c", "page-d"), seen);
        assertEquals(4, pages);
    }

    @Test
    void listRulesOmitsNextTokenWhenEverythingFits() {
        service.putRule("fit-a", null, null, "rate(1 minute)", RuleState.ENABLED, null, null, null, REGION);
        service.putRule("fit-b", null, null, "rate(1 minute)", RuleState.ENABLED, null, null, null, REGION);

        PaginatedResult<Rule> exact = service.listRules(null, null, 2, null, REGION);
        assertEquals(2, exact.items().size());
        assertNull(exact.nextToken());

        PaginatedResult<Rule> unbounded = service.listRules(null, null, null, null, REGION);
        assertEquals(2, unbounded.items().size());
        assertNull(unbounded.nextToken());
    }

    @Test
    void listRulesPagesOnACustomBusWithoutLeakingDefaultBusRules() {
        service.createEventBus("paging-bus", null, null, REGION);
        service.putRule("custom-1", "paging-bus", null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);
        service.putRule("custom-2", "paging-bus", null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);
        service.putRule("custom-3", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);

        PaginatedResult<Rule> first = service.listRules("paging-bus", "custom-", 1, null, REGION);
        assertEquals("custom-1", first.items().get(0).getName());
        assertNotNull(first.nextToken());

        PaginatedResult<Rule> second = service.listRules("paging-bus", "custom-", 1, first.nextToken(), REGION);
        assertEquals("custom-2", second.items().get(0).getName());
        assertNull(second.nextToken());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 101})
    void listRulesRejectsOutOfRangeLimit(int limit) {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.listRules(null, null, limit, null, REGION));
        assertEquals("ValidationException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("'" + limit + "' at 'limit'"), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not base64 !", "Zm9vOmJhcg"})
    void listRulesRejectsATokenItDidNotMint(String token) {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.listRules(null, null, 1, token, REGION));
        assertEquals("InvalidToken", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void listRulesRefusesAnEventBusThatDoesNotExist() {
        for (String bus : List.of("no-such-bus", "arn:aws:events:us-east-1:000000000000:event-bus/no-such-bus")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.listRules(bus, null, null, null, REGION));
            assertEquals("ResourceNotFoundException", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
            assertEquals("Event bus no-such-bus does not exist.", ex.getMessage());
        }
    }

    @Test
    void listRulesChecksLimitAndTokenConstraintsBeforeTheEventBus() {
        AwsException limit = assertThrows(AwsException.class,
                () -> service.listRules("no-such-bus", null, 101, null, REGION));
        assertEquals("ValidationException", limit.getErrorCode());
        assertTrue(limit.getMessage().contains("'101' at 'limit'"), limit.getMessage());

        AwsException token = assertThrows(AwsException.class,
                () -> service.listRules("no-such-bus", null, null, "", REGION));
        assertEquals("ValidationException", token.getErrorCode());
        assertEquals("NextToken must contain 1 to 2048 characters.", token.getMessage());
    }

    @Test
    void listRulesRefusesAnEventBusThatWasDeleted() {
        service.createEventBus("deleted-bus", null, null, REGION);
        service.deleteEventBus("deleted-bus", REGION);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.listRules("deleted-bus", null, null, null, REGION));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals("Event bus deleted-bus does not exist.", ex.getMessage());
    }

    @Test
    void listRulesReadsTheDefaultBusByNameAndByArn() {
        service.putRule("on-default", null, null, "rate(1 minute)", RuleState.ENABLED, null, null, null, REGION);

        assertEquals(List.of("on-default"), service.listRules("default", null, null, null, REGION)
                .items().stream().map(Rule::getName).toList());
        assertEquals(List.of("on-default"), service.listRules(
                "arn:aws:events:us-east-1:000000000000:event-bus/default", null, null, null, REGION)
                .items().stream().map(Rule::getName).toList());
    }

    // ──────────────────────────── Targets ────────────────────────────

    @Test
    void putAndListTargets() {
        service.putRule("my-rule", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);

        Target t1 = new Target();
        t1.setId("target-1");
        t1.setArn("arn:aws:sqs:us-east-1:000000000000:queue-1");

        Target t2 = new Target();
        t2.setId("target-2");
        t2.setArn("arn:aws:sqs:us-east-1:000000000000:queue-2");

        service.putTargets("my-rule", null, List.of(t1, t2), REGION);

        List<Target> targets = service.listTargetsByRule("my-rule", null, REGION);
        assertEquals(2, targets.size());
    }

    @Test
    void listTargetsByRulePagesEachTargetExactlyOnceInIdOrder() {
        putScheduledRuleWithTargets("paged-rule", "t3", "t1", "t2");

        PaginatedResult<Target> first = service.listTargetsByRule("paged-rule", null, 2, null, REGION);
        assertEquals(List.of("t1", "t2"), first.items().stream().map(Target::getId).toList());
        assertNotNull(first.nextToken());

        PaginatedResult<Target> second = service.listTargetsByRule("paged-rule", null, 2, first.nextToken(), REGION);
        assertEquals(List.of("t3"), second.items().stream().map(Target::getId).toList());
        assertNull(second.nextToken());
    }

    @Test
    void listTargetsByRuleRejectsATokenFromAnotherRule() {
        putScheduledRuleWithTargets("rule-a", "t1", "t2");
        putScheduledRuleWithTargets("rule-b", "t1", "t2");
        String token = service.listTargetsByRule("rule-a", null, 1, null, REGION).nextToken();

        AwsException ex = assertThrows(AwsException.class,
                () -> service.listTargetsByRule("rule-b", null, 1, token, REGION));
        assertEquals("InvalidToken", ex.getErrorCode());
    }

    @Test
    void listTargetsByRuleValidatesLimitBeforeLookingUpTheRule() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.listTargetsByRule("missing", null, 101, null, REGION));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void listTargetsByRuleStillListsATargetStoredWithoutAnId() {
        putScheduledRuleWithTargets("legacy-rule", "t1");
        Target withoutId = new Target();
        withoutId.setArn("arn:aws:sqs:us-east-1:000000000000:no-id");
        service.putTargets("legacy-rule", null, List.of(withoutId), REGION);

        PaginatedResult<Target> first = service.listTargetsByRule("legacy-rule", null, 1, null, REGION);
        assertNull(first.items().getFirst().getId());
        PaginatedResult<Target> second = service.listTargetsByRule("legacy-rule", null, 1, first.nextToken(), REGION);
        assertEquals("t1", second.items().getFirst().getId());
        assertNull(second.nextToken());
    }

    private void putScheduledRuleWithTargets(String rule, String... ids) {
        service.putRule(rule, null, null, "rate(1 minute)", RuleState.ENABLED, null, null, null, REGION);
        List<Target> targets = new ArrayList<>();
        for (String id : ids) {
            Target target = new Target();
            target.setId(id);
            target.setArn("arn:aws:sqs:us-east-1:000000000000:" + id);
            targets.add(target);
        }
        service.putTargets(rule, null, targets, REGION);
    }

    @Test
    void putTargetsIsIdempotent() {
        service.putRule("my-rule", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);

        Target t = new Target();
        t.setId("t1");
        t.setArn("arn:aws:sqs:us-east-1:000000000000:queue");

        service.putTargets("my-rule", null, List.of(t), REGION);
        t.setArn("arn:aws:sqs:us-east-1:000000000000:queue-updated");
        service.putTargets("my-rule", null, List.of(t), REGION);

        List<Target> targets = service.listTargetsByRule("my-rule", null, REGION);
        assertEquals(1, targets.size());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:queue-updated", targets.getFirst().getArn());
    }

    @Test
    void removeTargets() {
        service.putRule("my-rule", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);

        Target t1 = new Target();
        t1.setId("t1");
        t1.setArn("arn:aws:sqs:us-east-1:000000000000:queue-1");
        Target t2 = new Target();
        t2.setId("t2");
        t2.setArn("arn:aws:sqs:us-east-1:000000000000:queue-2");

        service.putTargets("my-rule", null, List.of(t1, t2), REGION);
        EventBridgeService.RemoveTargetsResult result = service.removeTargets(
                "my-rule", null, List.of("t1"), REGION);

        assertEquals(1, result.successfulCount());
        assertEquals(0, result.failedCount());
        assertEquals(1, service.listTargetsByRule("my-rule", null, REGION).size());
        verify(dispatcherMock).dropPendingRetries(
                service.describeRule("my-rule", null, REGION).getArn(), List.of("t1"));
    }

    @Test
    void putTargetsStoresRetryPolicyAndDeadLetterConfig() {
        service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue", null, null);
        target.setRoleArn("arn:aws:iam::000000000000:role/eventbridge-target");
        target.setRetryPolicy(new Target.RetryPolicy(4, 120));
        target.setDeadLetterConfig(new Target.DeadLetterConfig("arn:aws:sqs:us-east-1:000000000000:dlq"));

        service.putTargets("my-rule", null, List.of(target), REGION);

        Target stored = service.listTargetsByRule("my-rule", null, REGION).getFirst();
        assertEquals(target.getRoleArn(), stored.getRoleArn());
        assertEquals(new Target.RetryPolicy(4, 120), stored.getRetryPolicy());
        assertEquals(new Target.DeadLetterConfig("arn:aws:sqs:us-east-1:000000000000:dlq"),
                stored.getDeadLetterConfig());
    }

    @Test
    void crossAccountBusUpdateReplacesStoredTargetWithoutArn() {
        service.putRule("role-rule", null, "{}", null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("role-rule", null, List.of(new Target("bus", null, null, null)), REGION);
        String arn = "arn:aws:events:us-east-1:111111111111:event-bus/destination";

        service.putTargets("role-rule", null, List.of(new Target("bus", arn, null, null)), REGION);

        List<Target> stored = service.listTargetsByRule("role-rule", null, REGION);
        assertEquals(1, stored.size());
        assertEquals(arn, stored.getFirst().getArn());
        assertNull(stored.getFirst().getRoleArn());
    }

    @ParameterizedTest
    @CsvSource({
            "aws, us-east-1",
            "aws-us-gov, us-gov-west-1",
            "aws-cn, cn-north-1"
    })
    void omittedRoleOnCrossAccountBusUpdateRetainsTheStoredRole(String partition, String region) {
        service.putRule("role-rule", null, "{}", null, RuleState.ENABLED, null, null, null, region);
        String arn = "arn:" + partition + ":events:" + region + ":111111111111:event-bus/destination";
        Target original = new Target("bus", arn, null, null);
        original.setRoleArn("arn:" + partition + ":iam::000000000000:role/eventbridge-target");
        service.putTargets("role-rule", null, List.of(original), region);

        Target updated = new Target("bus", arn, "{\"updated\":true}", null);
        service.putTargets("role-rule", null, List.of(updated), region);

        Target stored = service.listTargetsByRule("role-rule", null, region).getFirst();
        assertEquals(original.getRoleArn(), stored.getRoleArn());
        assertEquals(updated.getInput(), stored.getInput());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:events:us-east-1:000000000000:event-bus/local",
            "arn:aws:states:us-east-1:111111111111:stateMachine:workflow",
            "arn:aws:events:us-east-1:111111111111:rule/other"
    })
    void omittedRoleDoesNotRetainRolesForOtherTargetTypes(String arn) {
        service.putRule("role-rule", null, "{}", null, RuleState.ENABLED, null, null, null, REGION);
        Target original = new Target("target", arn, null, null);
        original.setRoleArn("arn:aws:iam::000000000000:role/original");
        service.putTargets("role-rule", null, List.of(original), REGION);

        service.putTargets("role-rule", null, List.of(new Target("target", arn, null, null)), REGION);

        assertNull(service.listTargetsByRule("role-rule", null, REGION).getFirst().getRoleArn());
    }

    @Test
    void replacingCrossAccountBusArnOrIdDoesNotCopyTheOldRole() {
        service.putRule("role-rule", null, "{}", null, RuleState.ENABLED, null, null, null, REGION);
        String arn = "arn:aws:events:us-east-1:111111111111:event-bus/original";
        Target original = new Target("bus", arn, null, null);
        original.setRoleArn("arn:aws:iam::000000000000:role/original");
        service.putTargets("role-rule", null, List.of(original), REGION);

        service.putTargets("role-rule", null, List.of(new Target("other-id", arn, null, null)), REGION);
        service.putTargets("role-rule", null, List.of(new Target("bus", arn + "-changed", null, null)), REGION);

        assertTrue(service.listTargetsByRule("role-rule", null, REGION).stream()
                .allMatch(target -> target.getRoleArn() == null));
    }

    @Test
    void explicitRoleUpdateReplacesCrossAccountBusRole() {
        service.putRule("role-rule", null, "{}", null, RuleState.ENABLED, null, null, null, REGION);
        String arn = "arn:aws:events:us-east-1:111111111111:event-bus/destination";
        Target original = new Target("bus", arn, null, null);
        original.setRoleArn("arn:aws:iam::000000000000:role/original");
        service.putTargets("role-rule", null, List.of(original), REGION);
        Target updated = new Target("bus", arn, null, null);
        updated.setRoleArn("arn:aws:iam::000000000000:role/replacement");

        service.putTargets("role-rule", null, List.of(updated), REGION);

        List<Target> stored = service.listTargetsByRule("role-rule", null, REGION);
        assertEquals(1, stored.size());
        assertEquals(updated.getRoleArn(), stored.getFirst().getRoleArn());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1601})
    void putTargetsRejectsRoleArnOutsideModelLengthBounds(int length) {
        Target valid = new Target("valid", "arn:aws:states:us-east-1:000000000000:stateMachine:valid", null, null);
        Target invalid = new Target("invalid", valid.getArn(), null, null);
        String role = "r".repeat(length);
        invalid.setRoleArn(role);
        String constraint = length == 0 ? "greater than or equal to 1" : "less than or equal to 1600";

        assertPutTargetsValidation("1 validation error detected: Value '" + role + "' at "
                + "'targets.2.member.roleArn' failed to satisfy constraint: Member must have length " + constraint,
                valid, invalid);
    }

    @ParameterizedTest
    @ValueSource(ints = {38, 1600})
    void putTargetsAcceptsWellFormedRoleArnWithinModelLengthBounds(int length) {
        service.putRule("role-rule", null, "{}", null, RuleState.ENABLED, null, null, null, REGION);
        Target target = new Target("workflow", "arn:aws:states:us-east-1:000000000000:stateMachine:example", null, null);
        String prefix = "arn:aws:iam::000000000000:role/";
        target.setRoleArn(prefix + "r".repeat(length - prefix.length()));

        service.putTargets("role-rule", null, List.of(target), REGION);

        assertEquals(target.getRoleArn(), service.listTargetsByRule("role-rule", null, REGION).getFirst().getRoleArn());
    }

    @Test
    void putTargetsRejectsRoleArnThatOnlySatisfiesTheMinimumLength() {
        Target target = new Target("workflow", "arn:aws:states:us-east-1:000000000000:stateMachine:example", null, null);
        target.setRoleArn("r");

        assertPutTargetsValidation("Parameter r is not valid. Reason: Provided Arn is not in correct format.", target);
    }

    @Test
    void putTargetsRejectsRetryAttemptsAboveMaximumBeforeLookingUpTheRule() {
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue", null, null);
        target.setRetryPolicy(new Target.RetryPolicy(186, null));

        assertPutTargetsValidation("1 validation error detected: Value '186' at "
                + "'targets.1.member.retryPolicy.maximumRetryAttempts' failed to satisfy constraint: "
                + "Member must have value less than or equal to 185", target);
    }

    @Test
    void putTargetsRejectsEventAgeBelowMinimumOnTheSecondTarget() {
        Target valid = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue", null, null);
        valid.setRetryPolicy(new Target.RetryPolicy(0, 60));
        Target invalid = new Target("t2", "arn:aws:sqs:us-east-1:000000000000:queue", null, null);
        invalid.setRetryPolicy(new Target.RetryPolicy(null, 59));

        assertPutTargetsValidation("1 validation error detected: Value '59' at "
                + "'targets.2.member.retryPolicy.maximumEventAgeInSeconds' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 60", valid, invalid);
    }

    @Test
    void putTargetsRejectsEmptyDeadLetterArn() {
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue", null, null);
        target.setDeadLetterConfig(new Target.DeadLetterConfig(""));

        assertPutTargetsValidation("1 validation error detected: Value '' at "
                + "'targets.1.member.deadLetterConfig.arn' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", target);
    }

    @Test
    void putTargetsRejectsDeadLetterArnAboveMaximumLength() {
        String arn = "a".repeat(1601);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue", null, null);
        target.setDeadLetterConfig(new Target.DeadLetterConfig(arn));

        assertPutTargetsValidation("1 validation error detected: Value '" + arn + "' at "
                + "'targets.1.member.deadLetterConfig.arn' failed to satisfy constraint: "
                + "Member must have length less than or equal to 1600", target);
    }

    @Test
    @SuppressWarnings("unchecked")
    void putEventsHandsTheDispatcherTheRuleArnAndItsCurrentTargets() {
        Rule rule = service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                null, null, null, REGION);
        Target first = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets("my-rule", null, List.of(first), REGION);

        service.putEvents(List.of(Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}")), REGION);

        ArgumentCaptor<Supplier<List<Target>>> currentTargets = ArgumentCaptor.forClass(Supplier.class);
        verify(dispatcherMock).dispatch(eq(rule.getArn()), eq(first), anyString(), eq(REGION),
                currentTargets.capture());
        Target second = new Target("t2", "arn:aws:sqs:us-east-1:000000000000:queue-2", null, null);
        service.putTargets("my-rule", null, List.of(second), REGION);
        assertEquals(List.of("t1", "t2"),
                currentTargets.getValue().get().stream().map(Target::getId).toList());
    }

    @Test
    void putEventsDoesNotMatchAScheduleOnlyRule() {
        service.putRule("nightly", null, null, "rate(1 day)", RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets("nightly", null, List.of(target), REGION);

        service.putEvents(List.of(Map.of("Source", "aws.ecs", "DetailType", "ECS Deployment State Change",
                "Detail", "{}")), REGION);

        verify(dispatcherMock, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void putEventsMatchesARuleWithBothAPatternAndASchedule() {
        Rule rule = service.putRule("both", null, "{\"source\":[\"my.app\"]}", "rate(1 day)",
                RuleState.ENABLED, null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets("both", null, List.of(target), REGION);

        service.putEvents(List.of(Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}")), REGION);

        verify(dispatcherMock).dispatch(eq(rule.getArn()), eq(target), anyString(), eq(REGION), any());
    }

    @Test
    void publishServiceEventSendsTheEventToTheRegionsDefaultBus() throws Exception {
        Rule rule = service.putRule("emr", null, "{\"source\":[\"aws.emr\"]}", null, RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null);
        service.putTargets("emr", null, List.of(target), REGION);

        service.publishServiceEvent("aws.emr", "EMR Cluster State Change", "{\"state\":\"WAITING\"}", null, REGION);

        ArgumentCaptor<String> eventJson = ArgumentCaptor.forClass(String.class);
        verify(dispatcherMock).dispatch(eq(rule.getArn()), eq(target), eventJson.capture(), eq(REGION), any());
        JsonNode event = OBJECT_MAPPER.readTree(eventJson.getValue());
        assertEquals("aws.emr", event.path("source").asString());
        assertEquals("EMR Cluster State Change", event.path("detail-type").asString());
        assertEquals(REGION, event.path("region").asString());
        assertEquals(0, event.path("resources").size());
        assertEquals("WAITING", event.path("detail").path("state").asString());
    }

    @Test
    void publishServiceEventLeavesAnEntryTheBusRejectsUndelivered() {
        service.putRule("emr", null, "{\"source\":[\"aws.emr\"]}", null, RuleState.ENABLED,
                null, null, null, REGION);
        service.putTargets("emr", null,
                List.of(new Target("t1", "arn:aws:sqs:us-east-1:000000000000:queue-1", null, null)), REGION);

        assertDoesNotThrow(() -> service.publishServiceEvent("aws.emr", "EMR Cluster State Change", "not json",
                null, REGION));

        verify(dispatcherMock, never()).dispatch(anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void publishServiceEventPassesOverACallEventBridgeRefuses() {
        EventBridgeService refusing = spy(service);
        doThrow(new AwsException("InternalException", "unavailable", 500))
                .when(refusing).putEvents(anyList(), eq(REGION));

        assertDoesNotThrow(() -> refusing.publishServiceEvent("aws.emr", "EMR Cluster State Change", "{}", null,
                REGION));
    }

    @Test
    void publishServiceEventPassesOverAnyOtherFailure() {
        EventBridgeService faulty = spy(service);
        doThrow(new IllegalStateException("broken")).when(faulty).putEvents(anyList(), eq(REGION));

        assertDoesNotThrow(() -> faulty.publishServiceEvent("aws.emr", "EMR Cluster State Change", "{}", null,
                REGION));
    }

    private void assertPutTargetsValidation(String expectedMessage, Target... targets) {
        AwsException error = assertThrows(AwsException.class, () ->
                service.putTargets("missing-rule", null, List.of(targets), REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(expectedMessage, error.getMessage());
    }

    // ──────────────────────────── Pattern Matching ────────────────────────────

    @Test
    void matchesPatternNullPatternAlwaysMatches() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Order");
        assertTrue(service.matchesPattern(event, null));
        assertTrue(service.matchesPattern(event, ""));
    }

    @Test
    void matchesPatternBySource() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Order");

        assertTrue(service.matchesPattern(event, "{\"source\":[\"my.app\"]}"));
        assertFalse(service.matchesPattern(event, "{\"source\":[\"other.app\"]}"));
    }

    @Test
    void matchesPatternByDetailType() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "OrderCreated");

        assertTrue(service.matchesPattern(event, "{\"detail-type\":[\"OrderCreated\"]}"));
        assertFalse(service.matchesPattern(event, "{\"detail-type\":[\"OrderDeleted\"]}"));
    }

    @Test
    void matchesPatternBySourceAndDetailType() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "OrderCreated");

        assertTrue(service.matchesPattern(event,
                "{\"source\":[\"my.app\"],\"detail-type\":[\"OrderCreated\"]}"));
        assertFalse(service.matchesPattern(event,
                "{\"source\":[\"my.app\"],\"detail-type\":[\"OrderDeleted\"]}"));
    }

    @Test
    void matchesPatternByDetail() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"status\":\"CONFIRMED\",\"amount\":\"100\"}"
        );

        assertTrue(service.matchesPattern(event, "{\"detail\":{\"status\":[\"CONFIRMED\"]}}"));
        assertFalse(service.matchesPattern(event, "{\"detail\":{\"status\":[\"PENDING\"]}}"));
    }

    @Test
    void matchesPatternByNumericSeverity() {
        Map<String, Object> event = Map.of("Detail", "{\"severity\":7}");

        assertTrue(service.matchesPattern(event, "{\"detail\":{\"severity\":[7]}}"));
        assertTrue(service.matchesPattern(event, "{\"detail\":{\"severity\":[{\"numeric\":[\">=\",7]}]}}"));
        assertTrue(service.matchesPattern(event, "{\"detail\":{\"severity\":[{\"numeric\":[\">=\",6]}]}}"));
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.EventBridgeNumericPatterns#cases")
    void matchesPatternByNumericComparison(String value, String comparisons, boolean expected) {
        Map<String, Object> event = Map.of("Detail", "{\"value\":" + value + "}");
        String pattern = "{\"detail\":{\"value\":[{\"numeric\":[" + comparisons + "]}]}}";

        assertEquals(expected, service.matchesPattern(event, pattern));
        assertEquals(expected, service.testEventPattern(pattern, "{\"detail\":{\"value\":" + value + "}}"));
        service.putRule("valid-numeric", null, pattern, null, RuleState.ENABLED, null, null, null, REGION);
        assertEquals(pattern, service.describeRule("valid-numeric", null, REGION).getEventPattern());
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.EventBridgeNumericPatterns#invalidPatterns")
    void malformedNumericComparisonIsRejectedByPublicApis(String pattern) {
        for (String detail : List.of("{\"severity\":7}", "{\"severity\":\"7\"}", "{}")) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.testEventPattern(pattern, "{\"source\":\"example.test\",\"detail\":" + detail + "}"));
            assertEquals("InvalidEventPatternException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
        }
        AwsException error = assertThrows(AwsException.class, () -> service.putRule(
                "invalid-numeric", null, pattern, null, RuleState.ENABLED, null, null, null, REGION));
        assertEquals("InvalidEventPatternException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.listRules(null, null, REGION).isEmpty());
    }

    @Test
    void invalidNumericUpdateDoesNotMutateExistingRule() {
        String original = "{\"detail\":{\"value\":[7]}}";
        service.putRule("existing", null, original, null, RuleState.ENABLED, null, null, null, REGION);

        assertThrows(AwsException.class, () -> service.putRule("existing", null,
                "{\"detail\":{\"value\":[{\"numeric\":[]}]}}", null,
                RuleState.ENABLED, null, null, null, REGION));

        assertEquals(original, service.describeRule("existing", null, REGION).getEventPattern());
    }

    @Test
    void numericFieldNameIsNotConfusedWithNumericOperator() {
        assertTrue(service.testEventPattern("{\"detail\":{\"numeric\":[7]}}", "{\"detail\":{\"numeric\":7}}"));
    }

    @Test
    void exactLiteralsMatchArrayElements() {
        assertTrue(service.testEventPattern("{\"detail\":{\"value\":[7]}}", "{\"detail\":{\"value\":[3,7]}}"));
        assertFalse(service.testEventPattern("{\"detail\":{\"value\":[7]}}", "{\"detail\":{\"value\":[3,6]}}"));
    }

    @Test
    void numericComparisonDoesNotMatchMissingField() {
        assertFalse(service.matchesPattern(Map.of("Detail", "{}"),
                "{\"detail\":{\"value\":[{\"numeric\":[\">=\",0]}]}}"));
    }

    @Test
    void numericComparisonsCanBeAlternativesToLiterals() {
        String pattern = "{\"detail\":{\"value\":[{\"numeric\":[\"<\",0]},\"unknown\",{\"numeric\":[\">=\",7]}]}}";

        assertTrue(service.matchesPattern(Map.of("Detail", "{\"value\":-1}"), pattern));
        assertTrue(service.matchesPattern(Map.of("Detail", "{\"value\":\"unknown\"}"), pattern));
        assertTrue(service.matchesPattern(Map.of("Detail", "{\"value\":7}"), pattern));
        assertFalse(service.matchesPattern(Map.of("Detail", "{\"value\":3}"), pattern));
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 7, 8})
    void putEventsDispatchesOnlyWhenNumericSeverityMatches(int severity) {
        Rule rule = service.putRule("severity-rule", null,
                "{\"detail\":{\"severity\":[{\"numeric\":[\">=\",7]}]}}", null,
                RuleState.ENABLED, null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sns:us-east-1:000000000000:alerts", null, null);
        service.putTargets("severity-rule", null, List.of(target), REGION);

        EventBridgeService.PutEventsResult result = service.putEvents(List.of(Map.of(
                "Source", "example.test", "DetailType", "Example", "Detail", "{\"severity\":" + severity + "}")), REGION);

        assertEquals(0, result.failedCount());
        verify(dispatcherMock, Mockito.times(severity >= 7 ? 1 : 0))
                .dispatch(eq(rule.getArn()), eq(target), anyString(), eq(REGION), any());
    }

    @Test
    void testEventPatternMatchesEnvelopeTimeIdAndVersion() {
        String event = "{\"version\":\"0\",\"id\":\"7bf73129-1428-4cd3-a780-95db273d1602\","
                + "\"detail-type\":\"EC2 Instance State-change Notification\",\"source\":\"aws.ec2\","
                + "\"account\":\"123456789012\",\"time\":\"2017-10-02T18:43:48Z\",\"region\":\"us-east-1\","
                + "\"resources\":[],\"detail\":{\"state\":\"pending\"}}";

        assertTrue(service.testEventPattern("{\"time\":[{\"prefix\":\"2017-10-02\"}]}", event));
        assertFalse(service.testEventPattern("{\"time\":[{\"prefix\":\"2017-10-03\"}]}", event));
        assertTrue(service.testEventPattern("{\"id\":[\"7bf73129-1428-4cd3-a780-95db273d1602\"]}", event));
        assertFalse(service.testEventPattern("{\"id\":[\"another-id\"]}", event));
        assertTrue(service.testEventPattern("{\"version\":[\"0\"]}", event));
        assertFalse(service.testEventPattern("{\"version\":[\"1\"]}", event));
    }

    @Test
    void putEventsDispatchesOnlyWhenEventTimeMatches() {
        Rule rule = service.putRule("time-rule", null,
                "{\"time\":[{\"prefix\":\"2026-01-02\"}],\"id\":[{\"exists\":true}],\"version\":[\"0\"]}", null,
                RuleState.ENABLED, null, null, null, REGION);
        Target target = new Target("t1", "arn:aws:sns:us-east-1:000000000000:alerts", null, null);
        service.putTargets("time-rule", null, List.of(target), REGION);

        service.putEvents(List.of(
                Map.of("Source", "example.test", "DetailType", "Example", "Detail", "{}",
                        "Time", Instant.parse("2026-01-02T03:04:05.678Z")),
                Map.of("Source", "example.test", "DetailType", "Example", "Detail", "{}",
                        "Time", Instant.parse("2026-01-03T03:04:05Z"))), REGION);

        verify(dispatcherMock, Mockito.times(1))
                .dispatch(eq(rule.getArn()), eq(target), contains("\"time\":\"2026-01-02T03:04:05Z\""),
                        eq(REGION), any());
        verify(dispatcherMock, Mockito.times(1))
                .dispatch(eq(rule.getArn()), eq(target), anyString(), eq(REGION), any());
    }

    @Test
    void matchesPatternByResources() {
     Map<String, Object> event = Map.of(
        "Source", "my.app",
        "Detail", "Payload",
        "Resources", OBJECT_MAPPER.createArrayNode().add("resource1").add("resource2")
     );

     assertTrue(service.matchesPattern(event, "{\"resources\":[\"resource1\"]}"));
     assertTrue(service.matchesPattern(event, "{\"resources\":[\"resource2\"]}"));
     assertTrue(service.matchesPattern(event, "{\"resources\":[\"resource1\",\"resource2\"]}"));
     assertFalse(service.matchesPattern(event, "{\"resources\":[\"resource3\"]}"));
     assertFalse(service.matchesPattern(event, "{\"resources\":[\"*\"]}"));
    }

    @Test
    void putEventsReturnsEventIds() {
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}")
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);

        assertEquals(0, result.failedCount());
        assertEquals(1, result.entries().size());
        assertNotNull(result.entries().getFirst().get("EventId"));
    }

    @Test
    void putEventsFailsForNonExistentBus() {
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "my.app", "DetailType", "Test",
                        "Detail", "{}", "EventBusName", "non-existent-bus")
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);
        assertEquals(1, result.failedCount());
    }

    /**
     * A request's entry for an event bus that does not exist is answered as published and dropped: it gets an
     * event id, is not counted as failed and reaches no rule, the default bus's included. An entry that is not
     * valid still fails, whatever bus it names.
     */
    @Test
    void aRequestsEntryForANonExistentBusIsAnsweredAsPublishedAndDropped() {
        service.putRule("on-my-app", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:us-east-1:000000000000:queue-1");
        service.putTargets("on-my-app", null, List.of(target), REGION);

        EventBridgeService.PutEventsResult result = service.putEventsFromRequest(List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}", "EventBusName", "non-existent-bus"),
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}"),
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{", "EventBusName", "non-existent-bus")),
                REGION);

        assertEquals(1, result.failedCount());
        assertEquals(3, result.entries().size());
        assertNotNull(result.entries().get(0).get("EventId"));
        assertNull(result.entries().get(0).get("ErrorCode"));
        assertNotNull(result.entries().get(1).get("EventId"));
        assertEquals("MalformedDetail", result.entries().get(2).get("ErrorCode"));
        verify(dispatcherMock).dispatch(anyString(), any(Target.class),
                contains("\"id\":\"" + result.entries().get(1).get("EventId") + "\""), anyString(), any());
        verify(dispatcherMock).dispatch(anyString(), any(Target.class), anyString(), anyString(), any());
    }

    @Test
    void putEventsOnCustomBusOmitsEventBusNameFromDeliveredEnvelope() throws Exception {
        service.createEventBus("orders", null, null, REGION);
        service.putRule("r1", "orders", "{\"source\":[\"shop\"]}", null, RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target();
        target.setId("1");
        target.setArn("arn:aws:sqs:us-east-1:000000000000:ebq");
        service.putTargets("r1", "orders", List.of(target), REGION);

        EventBridgeService.PutEventsResult result = service.putEvents(List.of(Map.of(
                "EventBusName", "orders",
                "Source", "shop",
                "DetailType", "Order Shipped",
                "Detail", "{\"id\":1}")), REGION);

        assertEquals(0, result.failedCount());
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(dispatcherMock).dispatch(anyString(), eq(target), payloadCaptor.capture(), eq(REGION), any());
        JsonNode envelope = OBJECT_MAPPER.readTree(payloadCaptor.getValue());
        assertFalse(envelope.has("event-bus-name"));
        Set<String> fieldNames = new HashSet<>();
        envelope.propertyNames().iterator().forEachRemaining(fieldNames::add);
        assertEquals(Set.of("version", "id", "source", "detail-type", "account", "time", "region", "resources", "detail"),
                fieldNames);
    }

    @Test
    void putEventsShouldInvokeLambdaTarget() {
        service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                "A test rule", null, null, REGION);
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:lambda:us-east-1:000000000000:function:my-function");
        service.putTargets("my-rule", null, List.of(target), "us-east-1");

        ArrayNode resources = OBJECT_MAPPER.createArrayNode().add("resource1");
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}", "Resources", resources)
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);
        assertEquals(0, result.failedCount());
        assertEquals(1, result.entries().size());
        assertNotNull(result.entries().getFirst().get("EventId"));
        verify(dispatcherMock).dispatch(anyString(), eq(target), any(String.class), eq(REGION), any());
    }

    @Test
    void putEventsShouldInvokeSqsTarget() {
        service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                "A test rule", null, null, REGION);
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:us-east-1:000000000000:my-queue");
        service.putTargets("my-rule", null, List.of(target), "us-east-1");

        ArrayNode resources = OBJECT_MAPPER.createArrayNode().add("resource1");
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}", "Resources", resources)
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);
        assertEquals(0, result.failedCount());
        assertEquals(1, result.entries().size());
        assertNotNull(result.entries().getFirst().get("EventId"));
        verify(dispatcherMock).dispatch(anyString(), eq(target), any(String.class), eq(REGION), any());
    }

    @Test
    void putEventsShouldInvokeSnsTarget() {
        service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                "A test rule", null, null, REGION);
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sns:us-east-1:000000000000:my-topic");
        service.putTargets("my-rule", null, List.of(target), "us-east-1");

        ArrayNode resources = OBJECT_MAPPER.createArrayNode().add("resource1");
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}", "Resources", resources)
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);
        assertEquals(0, result.failedCount());
        assertEquals(1, result.entries().size());
        assertNotNull(result.entries().getFirst().get("EventId"));
        verify(dispatcherMock).dispatch(anyString(), eq(target), any(String.class), eq(REGION), any());
    }

    @Test
    void matchesPatternBySourcePrefix_matches() {
        Map<String, Object> event = Map.of("Source", "com.example.myapp", "DetailType", "Order");
        assertTrue(service.matchesPattern(event, "{\"source\":[{\"prefix\":\"com.example\"}]}"));
    }

    @Test
    void matchesPatternBySourcePrefix_noMatch() {
        Map<String, Object> event = Map.of("Source", "org.example.myapp", "DetailType", "Order");
        assertFalse(service.matchesPattern(event, "{\"source\":[{\"prefix\":\"com.example\"}]}"));
    }

    @Test
    void matchesPatternBySuffix_matches() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "order.json");
        assertTrue(service.matchesPattern(event, "{\"detail-type\":[{\"suffix\":\".json\"}]}"));
    }

    @Test
    void matchesPatternBySuffix_noMatch() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "order.xml");
        assertFalse(service.matchesPattern(event, "{\"detail-type\":[{\"suffix\":\".json\"}]}"));
    }

    @Test
    void matchesPatternByPrefixEqualsIgnoreCase_matchesTheAffixInAnyCase() {
        String pattern = "{\"source\":[{\"prefix\":{\"equals-ignore-case\":\"EventB\"}}]}";
        assertTrue(service.matchesPattern(Map.of("Source", "EventBridge", "DetailType", "Order"), pattern));
        assertTrue(service.matchesPattern(Map.of("Source", "eventbridge", "DetailType", "Order"), pattern));
    }

    @Test
    void matchesPatternByPrefixEqualsIgnoreCase_noMatch() {
        String pattern = "{\"source\":[{\"prefix\":{\"equals-ignore-case\":\"EventB\"}}]}";
        assertFalse(service.matchesPattern(Map.of("Source", "lambda", "DetailType", "Order"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "event", "DetailType", "Order"), pattern));
    }

    @Test
    void matchesPatternBySuffixEqualsIgnoreCase_matchesTheAffixInAnyCase() {
        String pattern = "{\"detail-type\":[{\"suffix\":{\"equals-ignore-case\":\".png\"}}]}";
        assertTrue(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "photo.PNG"), pattern));
        assertTrue(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "photo.png"), pattern));
    }

    @Test
    void matchesPatternBySuffixEqualsIgnoreCase_noMatch() {
        String pattern = "{\"detail-type\":[{\"suffix\":{\"equals-ignore-case\":\".png\"}}]}";
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "a.jpg"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "PNG"), pattern));
    }

    @Test
    void matchesPatternByAffixObjectWithoutEqualsIgnoreCase_matchesNothing() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "order.json");
        assertFalse(service.matchesPattern(event, "{\"source\":[{\"prefix\":{\"anything\":\"my\"}}]}"));
        assertFalse(service.matchesPattern(event, "{\"detail-type\":[{\"suffix\":{}}]}"));
    }

    @Test
    void matchesPatternByAffixEqualsIgnoreCaseWithAnotherKey_matchesNothing() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "order.json");
        assertFalse(service.matchesPattern(event,
                "{\"source\":[{\"prefix\":{\"equals-ignore-case\":\"MY\",\"extra\":1}}]}"));
        assertFalse(service.matchesPattern(event,
                "{\"detail-type\":[{\"suffix\":{\"equals-ignore-case\":\".JSON\",\"extra\":1}}]}"));
    }

    @Test
    void matchesPatternByWildcard_matchesOnlyTheKeysItsStarsCover() {
        String pattern = "{\"detail\":{\"object\":{\"key\":[{\"wildcard\":\"templates/*/v*/.switchboard.yaml\"}]}}}";
        assertTrue(service.matchesPattern(objectCreated("templates/switchboard/v1.2.3/.switchboard.yaml"), pattern));
        assertFalse(service.matchesPattern(objectCreated("templates/switchboard/v1.2.3/assets/Mutation.js"), pattern));
        assertFalse(service.matchesPattern(objectCreated("configs/switchboard/v1.2.3/.switchboard.yaml"), pattern));
    }

    @Test
    void matchesPatternByWildcard_isAnchoredAndAStarMatchesNothingToo() {
        assertTrue(service.matchesPattern(objectCreated("dir/a.png"), wildcardOnKey("dir/*.png")));
        assertTrue(service.matchesPattern(objectCreated("dir/.png"), wildcardOnKey("dir/*.png")));
        assertFalse(service.matchesPattern(objectCreated("dir/a.png.txt"), wildcardOnKey("dir/*.png")));
        assertFalse(service.matchesPattern(objectCreated("top/dir/a.png"), wildcardOnKey("dir/*.png")));
        assertTrue(service.matchesPattern(objectCreated("a.b"), wildcardOnKey("a.b")));
        assertFalse(service.matchesPattern(objectCreated("axb"), wildcardOnKey("a.b")));
    }

    @Test
    void matchesPatternByWildcard_takesABackslashedStarOrBackslashLiterally() {
        // The pattern's JSON is "dir/\\*.png": a literal star.
        assertTrue(service.matchesPattern(objectCreated("dir/*.png"), wildcardOnKey("dir/\\\\*.png")));
        assertFalse(service.matchesPattern(objectCreated("dir/a.png"), wildcardOnKey("dir/\\\\*.png")));
        // "a\\\\*": a literal backslash, then a star.
        assertTrue(service.matchesPattern(objectCreated("a\\b"), wildcardOnKey("a\\\\\\\\*")));
        assertFalse(service.matchesPattern(objectCreated("ab"), wildcardOnKey("a\\\\\\\\*")));
    }

    @Test
    void matchesPatternByWildcard_matchesNoValueThatIsNotAString() {
        Map<String, Object> event = Map.of("Source", "my.app", "Detail", "{\"size\":12}");
        assertFalse(service.matchesPattern(event, "{\"detail\":{\"size\":[{\"wildcard\":\"*\"}]}}"));
        assertFalse(service.matchesPattern(event, "{\"detail\":{\"other\":[{\"wildcard\":\"*\"}]}}"));
    }

    @ParameterizedTest
    @CsvSource({
            "10.0.0.0/24, 10.0.0.0, true",
            "10.0.0.0/24, 10.0.0.255, true",
            "10.0.0.0/24, 10.0.1.0, false",
            "10.0.0.0/24, 9.255.255.255, false",
            "10.0.0.5/24, 10.0.0.9, true",
            "10.8.0.0/16, 10.008.3.4, true",
            "10.0.0.0/8/, 10.0.0.1, true",
            "10.0.0.0/8/, 11.0.0.1, false",
            "010.0.0.0/8, 10.0.0.1, true",
            "10.0.0.1/31, 10.0.0.0, true",
            "10.0.0.1/31, 10.0.0.2, false",
            "2001:db8::/32, 2001:db8::1, true",
            "2001:db8::/32, 2001:0DB8:0:0:0:0:0:1, true",
            "2001:db8::/32, 2001:db9::1, false",
            "2001:db8::/32, 10.0.0.1, false",
            "10.0.0.0/8, 2001:db8::1, false",
            "2001:db8::1/127, 2001:db8::, true",
            "2001:db8::1/127, 2001:db8::2, false",
            "0.0.0.0/0, 203.0.113.7, true",
            "0.0.0.0/0, 2001:db8::1, true",
            "::/0, 2001:db8::1, true",
            "::/0, 203.0.113.7, true",
            "0.0.0.0/0, localhost, false"
    })
    void matchesPatternByCidr_matchesOnlyAddressesInTheBlock(String cidr, String address, boolean expected) {
        String pattern = cidrOnSourceIp("\"" + cidr + "\"");
        assertDoesNotThrow(() -> service.validateEventPattern(pattern));
        assertEquals(expected, service.matchesPattern(callFrom("\"" + address + "\""), pattern));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"localhost\"", "\"10.5\"", "\"10.0.0\"", "\"10.0.0.256\"", "\"167772165\"",
            "\"10.0.0.5/32\"", "\"10.0.0.5:443\"", "\" 10.0.0.5\"", "\"[10.0.0.5]\"", "\"::ffff:10.0.0.5\"",
            "167772165", "true", "null", "{\"ip\":\"10.0.0.5\"}", "[]"})
    void matchesPatternByCidr_matchesNoValueThatIsNotAFullAddress(String value) {
        assertFalse(service.matchesPattern(callFrom(value), cidrOnSourceIp("\"10.0.0.0/8\"")));
    }

    /** aws/event-ruler reads the hex spelling of an IPv4-mapped address as the IPv4 address. */
    @Test
    void matchesPatternByCidr_readsAMappedAddressInHexAsIpv4() {
        assertTrue(service.matchesPattern(callFrom("\"::ffff:a00:5\""), cidrOnSourceIp("\"10.0.0.0/8\"")));
    }

    @Test
    void matchesPatternByCidr_matchesAnyElementOfAList() {
        String pattern = cidrOnSourceIp("\"10.0.0.0/8\"");
        assertTrue(service.matchesPattern(callFrom("[\"1.1.1.1\",\"10.0.0.5\"]"), pattern));
        assertFalse(service.matchesPattern(callFrom("[\"1.1.1.1\",\"2.2.2.2\"]"), pattern));
    }

    @Test
    void matchesPatternByCidr_worksInsideOr() {
        String pattern = "{\"$or\":[{\"source\":[\"other.app\"]},"
                + "{\"detail\":{\"sourceIPAddress\":[{\"cidr\":\"10.0.0.0/24\"}]}}]}";
        assertTrue(service.matchesPattern(callFrom("\"10.0.0.5\""), pattern));
        assertFalse(service.matchesPattern(callFrom("\"10.0.1.5\""), pattern));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"10.0.0.5/32\"          | IPv4 mask bits must be < 32",
            "\"10.0.0.0/33\"          | IPv4 mask bits must be < 32",
            "\"2001:db8::1/128\"      | IPv6 mask bits must be < 128",
            "\"2001:db8::/129\"       | IPv6 mask bits must be < 128",
            "\"10.0.0.1\"             | Malformed CIDR, one '/' required",
            "\"10.0.0.0/8/8\"         | Malformed CIDR, one '/' required",
            "\"10.0.0.0/\"            | Malformed CIDR, one '/' required",
            "\"10.0.0.0//\"           | Malformed CIDR, one '/' required",
            "\"10.0.0.0//8\"          | Malformed CIDR, one '/' required",
            "\"/\"                    | Malformed CIDR, one '/' required",
            "\"\"                     | Malformed CIDR, one '/' required",
            "\"10.0.0.0/ \"           | Malformed CIDR, mask bits must be an integer",
            "\"10.0.0.0/x\"           | Malformed CIDR, mask bits must be an integer",
            "\"10.0.0.0/-1\"          | Malformed CIDR, mask bits must not be negative",
            "\"10.5/16\"              | Nonstandard IP address: 10.5",
            "\"10.5/x\"               | Malformed CIDR, mask bits must be an integer",
            "\"10.5/64\"              | Nonstandard IP address: 10.5",
            "\"/24\"                  | `Nonstandard IP address: `",
            "\"localhost/24\"         | Nonstandard IP address: localhost",
            "\"2001:db8::g/64\"       | Nonstandard IP address: 2001:db8::g",
            "\"10.0.0.256/24\"        | Invalid IP address: 10.0.0.256",
            "\"10.0.0.256/64\"        | Invalid IP address: 10.0.0.256",
            "\"2001:db8::1::/64\"     | Invalid IP address: 2001:db8::1::",
            "\"2001:db8:1/64\"        | Invalid IP address: 2001:db8:1",
            "\"::ffff:192.0.2.0/120\" | Nonstandard IP address: ::ffff:192.0.2.0",
            "24                       | prefix match pattern must be a string",
            "null                     | prefix match pattern must be a string",
            "[\"10.1.0.0/16\"]        | prefix match pattern must be a string"
    }, quoteCharacter = '`')
    void refusedCidrBlockIsRejectedByPublicApis(String cidr, String reason) {
        String filter = cidrOnSourceIp(cidr);
        for (String pattern : List.of(filter, "{\"$or\":[{\"source\":[\"a\"]}," + filter + "]}")) {
            AwsException put = assertThrows(AwsException.class, () -> service.putRule(
                    "refused-cidr", null, pattern, null, RuleState.ENABLED, null, null, null, REGION));
            AwsException test = assertThrows(AwsException.class,
                    () -> service.testEventPattern(pattern, "{\"source\":\"example.test\",\"detail\":{}}"));
            for (AwsException error : List.of(put, test)) {
                assertEquals("InvalidEventPatternException", error.getErrorCode());
                assertEquals("Event pattern is not valid. Reason: " + reason, error.getMessage());
                assertEquals(400, error.getHttpStatus());
            }
        }
        assertTrue(service.listRules(null, null, REGION).isEmpty());
    }

    private static Map<String, Object> callFrom(String sourceIpJson) {
        return Map.of("Source", "my.app", "Detail", "{\"sourceIPAddress\":" + sourceIpJson + "}");
    }

    private static String cidrOnSourceIp(String cidrJson) {
        return "{\"detail\":{\"sourceIPAddress\":[{\"cidr\":" + cidrJson + "}]}}";
    }

    private static Map<String, Object> objectCreated(String key) {
        try {
            String detail = OBJECT_MAPPER.writeValueAsString(
                    Map.of("bucket", Map.of("name", "registry"), "object", Map.of("key", key)));
            return Map.of("Source", "aws.s3", "DetailType", "Object Created", "Detail", detail);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> executionStatusChange(String executionArn) {
        try {
            String detail = OBJECT_MAPPER.writeValueAsString(Map.of("executionArn", executionArn, "status", "SUCCEEDED"));
            return Map.of("Source", "aws.states", "DetailType", "Step Functions Execution Status Change",
                    "Detail", detail);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String wildcardOnKey(String wildcardJson) {
        return "{\"detail\":{\"object\":{\"key\":[{\"wildcard\":\"" + wildcardJson + "\"}]}}}";
    }

    @Test
    void matchesPatternByEqualsIgnoreCase_matches() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "PROD");
        assertTrue(service.matchesPattern(event, "{\"detail-type\":[{\"equals-ignore-case\":\"prod\"}]}"));
    }

    @Test
    void matchesPatternByEqualsIgnoreCase_noMatch() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "PROD");
        assertFalse(service.matchesPattern(event, "{\"detail-type\":[{\"equals-ignore-case\":\"dev\"}]}"));
    }

    @Test
    void matchesPatternByAnythingBut_matches() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Order");
        assertTrue(service.matchesPattern(event, "{\"detail-type\":[{\"anything-but\":[\"Payment\"]}]}"));
    }

    @Test
    void matchesPatternByAnythingBut_noMatch() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Payment");
        assertFalse(service.matchesPattern(event, "{\"detail-type\":[{\"anything-but\":[\"Payment\"]}]}"));
    }

    @Test
    void matchesPatternByAnythingButPrefix_matches() {
        Map<String, Object> event = Map.of("Source", "com.example.app", "DetailType", "Order");
        assertTrue(service.matchesPattern(event, "{\"source\":[{\"anything-but\":{\"prefix\":\"aws.\"}}]}"));
    }

    @Test
    void matchesPatternByAnythingButPrefix_noMatch() {
        Map<String, Object> event = Map.of("Source", "aws.events", "DetailType", "Order");
        assertFalse(service.matchesPattern(event, "{\"source\":[{\"anything-but\":{\"prefix\":\"aws.\"}}]}"));
    }

    @Test
    void matchesPatternByAnythingButPrefixList_excludesEveryListedPrefix() {
        String pattern = "{\"source\":[{\"anything-but\":{\"prefix\":[\"aws.\",\"fds.\"]}}]}";
        assertTrue(service.matchesPattern(Map.of("Source", "com.example.app", "DetailType", "Order"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "aws.events", "DetailType", "Order"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "fds.wm", "DetailType", "Order"), pattern));
    }

    @Test
    void matchesPatternByAnythingButSuffix_excludesTheSuffix() {
        String pattern = "{\"detail-type\":[{\"anything-but\":{\"suffix\":\".txt\"}}]}";
        assertTrue(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "order.json"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "order.txt"), pattern));
    }

    @Test
    void matchesPatternByAnythingButSuffixList_excludesEveryListedSuffix() {
        String pattern = "{\"detail-type\":[{\"anything-but\":{\"suffix\":[\".txt\",\".rtf\"]}}]}";
        assertTrue(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "order.json"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "order.txt"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "order.rtf"), pattern));
    }

    @Test
    void matchesPatternByAnythingButEqualsIgnoreCase_excludesAnyCasing() {
        String pattern = "{\"detail-type\":[{\"anything-but\":{\"equals-ignore-case\":\"initializing\"}}]}";
        assertTrue(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "running"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "INITIALIZING"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "initializing"), pattern));
    }

    @Test
    void matchesPatternByAnythingButEqualsIgnoreCaseList_excludesEveryListedValue() {
        String pattern = "{\"detail-type\":[{\"anything-but\":{\"equals-ignore-case\":[\"initializing\",\"stopped\"]}}]}";
        assertTrue(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "running"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "Initializing"), pattern));
        assertFalse(service.matchesPattern(Map.of("Source", "my.app", "DetailType", "STOPPED"), pattern));
    }

    @Test
    void matchesPatternByAnythingButWildcard_excludesTheKeysItsStarsCover() {
        String pattern = "{\"detail\":{\"object\":{\"key\":[{\"anything-but\":{\"wildcard\":\"*/lib/*\"}}]}}}";
        assertTrue(service.matchesPattern(objectCreated("app/src/main.js"), pattern));
        assertFalse(service.matchesPattern(objectCreated("app/lib/util.js"), pattern));
    }

    @Test
    void matchesPatternByAnythingButWildcard_matchesAnExecutionArnWithoutASlash() {
        // Step Functions publishes Distributed Map child executions as ...:execution:<machine>/<runLabel>:<id>.
        // Rules exclude them with this pattern, so a top-level execution must still match.
        String pattern = "{\"detail\":{\"executionArn\":[{\"anything-but\":{\"wildcard\":\"*:execution:*/*\"}}]}}";
        assertTrue(service.matchesPattern(executionStatusChange(
                "arn:aws:states:us-east-1:000000000000:execution:main-probe:abc"), pattern));
        assertFalse(service.matchesPattern(executionStatusChange(
                "arn:aws:states:us-east-1:000000000000:execution:main-probe/mapRun1:abc"), pattern));
    }

    @Test
    void matchesPatternByAnythingButWildcardList_excludesEveryListedWildcard() {
        String pattern = "{\"detail\":{\"object\":{\"key\":[{\"anything-but\":{\"wildcard\":[\"*/lib/*\",\"*/bin/*\"]}}]}}}";
        assertTrue(service.matchesPattern(objectCreated("app/src/main.js"), pattern));
        assertFalse(service.matchesPattern(objectCreated("app/lib/util.js"), pattern));
        assertFalse(service.matchesPattern(objectCreated("app/bin/run.sh"), pattern));
    }

    @Test
    void matchesPatternByAnythingButWildcard_honoursEscapedStars() {
        String pattern = "{\"detail\":{\"object\":{\"key\":[{\"anything-but\":{\"wildcard\":\"dir/\\\\*.png\"}}]}}}";
        assertFalse(service.matchesPattern(objectCreated("dir/*.png"), pattern));
        assertTrue(service.matchesPattern(objectCreated("dir/a.png"), pattern));
    }

    @Test
    void matchesPatternByAnythingButObjectForms_requireAStringField() {
        Map<String, Object> noKey = Map.of("Source", "aws.s3", "DetailType", "Object Created", "Detail", "{}");
        for (String form : List.of(
                "{\"prefix\":\"a\"}", "{\"suffix\":\"a\"}", "{\"equals-ignore-case\":\"a\"}", "{\"wildcard\":\"*a*\"}")) {
            String pattern = "{\"detail\":{\"object\":{\"key\":[{\"anything-but\":" + form + "}]}}}";
            assertFalse(service.matchesPattern(noKey, pattern), form + " must not match a missing field");
        }
    }

    @Test
    void matchesPatternByDetailPrefixField_matches() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"status\":\"CONFIRMED_BY_USER\"}"
        );
        assertTrue(service.matchesPattern(event, "{\"detail\":{\"status\":[{\"prefix\":\"CONFIRMED\"}]}}"));
    }

    @Test
    void matchesPatternByExists_matches() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"status\":\"CONFIRMED\"}"
        );
        assertTrue(service.matchesPattern(event, "{\"detail\":{\"status\":[{\"exists\":true}]}}"));
        assertTrue(service.matchesPattern(event, "{\"detail\":{\"other\":[{\"exists\":false}]}}"));
    }

    @Test
    void matchesPatternByExistsTreatsIntermediateObjectAsAbsent() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"status\":{\"nested\":\"v\"}}"
        );
        assertFalse(service.matchesPattern(event, "{\"detail\":{\"status\":[{\"exists\":true}]}}"));
        assertTrue(service.matchesPattern(event, "{\"detail\":{\"status\":[{\"exists\":false}]}}"));
    }

    @Test
    void matchesPatternByExistsChecksEntireArrayForLeafValues() {
        String presentPattern = "{\"detail\":{\"status\":[{\"exists\":true}]}}";
        String absentPattern = "{\"detail\":{\"status\":[{\"exists\":false}]}}";
        for (String value : List.of("{}", "[]", "[{}]", "[[]]", "[[{}]]")) {
            Map<String, Object> event = Map.of("Detail", "{\"status\":" + value + "}");
            assertFalse(service.matchesPattern(event, presentPattern), value);
            assertTrue(service.matchesPattern(event, absentPattern), value);
        }
        for (String value : List.of("null", "\"ok\"", "[{},[1]]")) {
            Map<String, Object> event = Map.of("Detail", "{\"status\":" + value + "}");
            assertTrue(service.matchesPattern(event, presentPattern), value);
            assertFalse(service.matchesPattern(event, absentPattern), value);
        }
    }

    @Test
    void matchesPatternByExistsTreatsMissingParentAsAbsent() {
        String pattern = "{\"detail\":{\"parent\":{\"child\":[{\"exists\":false}]}}}";
        for (String detail : List.of("{}", "{\"parent\":null}", "{\"parent\":\"plain\"}")) {
            assertTrue(service.matchesPattern(Map.of("Detail", detail), pattern), detail);
        }
    }

    @Test
    void matchesPatternByEmptyNestedDetailRequiresObject() {
        String pattern = "{\"detail\":{\"parent\":{}}}";
        for (String detail : List.of("{}", "{\"parent\":null}", "{\"parent\":[]}",
                "{\"parent\":\"plain\"}")) {
            assertFalse(service.matchesPattern(Map.of("Detail", detail), pattern), detail);
        }
        for (String detail : List.of("{\"parent\":{}}", "{\"parent\":[{}]}")) {
            assertTrue(service.matchesPattern(Map.of("Detail", detail), pattern), detail);
        }
    }

    @Test
    void matchesPatternByEmptyOrBranchDoesNotMatchMissingParent() {
        Map<String, Object> event = Map.of("Detail", "{}");
        assertFalse(service.matchesPattern(event, "{\"detail\":{\"parent\":{\"$or\":[{}]}}}"));
        assertTrue(service.matchesPattern(event,
                "{\"detail\":{\"parent\":{\"$or\":[{},{\"child\":[{\"exists\":false}]}]}}}"));
    }

    @Test
    void matchesPatternByAccount_matches() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Order");
        assertTrue(service.matchesPattern(event, "{\"account\":[\"000000000000\"]}"));
    }

    @Test
    void matchesPatternByAccount_noMatch() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Order");
        assertFalse(service.matchesPattern(event, "{\"account\":[\"999999999999\"]}"));
    }

    @Test
    void matchesPatternByRegion_matches() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Order");
        assertTrue(service.matchesPattern(event, "{\"region\":[\"us-east-1\"]}"));
    }

    @Test
    void matchesPatternByRegion_noMatch() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "Order");
        assertFalse(service.matchesPattern(event, "{\"region\":[\"eu-west-1\"]}"));
    }

    @Test
    void matchesPatternByNestedDetail_matches() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"object\":{\"path\":\"uploads/image.png\",\"size\":1024}}"
        );
        assertTrue(service.matchesPattern(event,
                "{\"detail\":{\"object\":{\"path\":[{\"prefix\":\"uploads/\"}]}}}"));
    }

    @Test
    void matchesPatternByNestedDetail_noMatch() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"object\":{\"path\":\"downloads/file.txt\",\"size\":1024}}"
        );
        assertFalse(service.matchesPattern(event,
                "{\"detail\":{\"object\":{\"path\":[{\"prefix\":\"uploads/\"}]}}}"));
    }

    @Test
    void matchesPatternByDeeplyNestedDetail() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"a\":{\"b\":{\"c\":\"deep-value\"}}}"
        );
        assertTrue(service.matchesPattern(event,
                "{\"detail\":{\"a\":{\"b\":{\"c\":[\"deep-value\"]}}}}"));
        assertFalse(service.matchesPattern(event,
                "{\"detail\":{\"a\":{\"b\":{\"c\":[\"wrong\"]}}}}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"detail\":{\"items\":{\"id\":[\"a\"]}}}|{\"items\":[{\"id\":\"a\"}]}|true",
            "{\"detail\":{\"items\":{\"id\":[\"a\"]}}}|{\"items\":[{\"id\":\"b\"},{\"id\":\"a\"}]}|true",
            "{\"detail\":{\"items\":{\"id\":[\"a\"]}}}|{\"items\":[{\"id\":\"b\"},{\"id\":\"c\"}]}|false",
            "{\"detail\":{\"tags\":[{\"exists\":false}]}}|{\"tags\":[]}|true",
            "{\"detail\":{\"tags\":[{\"exists\":true}]}}|{\"tags\":[]}|false",
            "{\"detail\":{\"tags\":[{\"exists\":false}]}}|{\"tags\":[\"a\"]}|false",
            "{\"detail\":{\"tags\":[{\"exists\":true}]}}|{\"tags\":[\"a\"]}|true"
    })
    void matchesPatternAgainstArrayDetail(String pattern, String detail, boolean expected) {
        Map<String, Object> event = Map.of("Source", "my.app", "Detail", detail);
        assertEquals(expected, service.matchesPattern(event, pattern));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"source\":[\"my.app\"],\"detailType\":[\"OrderCreated\"]}",
            "{\"Source\":[\"my.app\"]}",
            "{\"metadata\":{\"id\":[\"1\"]}}",
            "{\"$or\":[{\"source\":[\"other.app\"]},{\"status\":[\"new\"]}]}"
    })
    void matchesPatternByFieldTheEventDoesNotHave_noMatch(String pattern) {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "OrderCreated");
        assertFalse(service.matchesPattern(event, pattern));
    }

    @Test
    void matchesPatternByExistsFalseOnFieldTheEventDoesNotHave_matches() {
        Map<String, Object> event = Map.of("Source", "my.app", "DetailType", "OrderCreated");
        assertTrue(service.matchesPattern(event,
                "{\"source\":[\"my.app\"],\"replay-name\":[{\"exists\":false}]}"));
    }

    @Test
    void testEventPatternMatchesAnyTopLevelFieldOfTheEvent() {
        String event = "{\"source\":\"my.app\",\"tenant\":\"a\",\"meta\":{\"id\":7}}";
        assertTrue(service.testEventPattern("{\"tenant\":[\"a\"],\"meta\":{\"id\":[7]}}", event));
        assertFalse(service.testEventPattern("{\"tenant\":[\"b\"]}", event));
        assertFalse(service.testEventPattern("{\"tenant\":[{\"exists\":false}]}", event));
    }

    @Test
    void matchesPatternTopLevelOr_firstBranchMatches() {
        Map<String, Object> event = Map.of("Source", "aws.ec2", "DetailType", "Other");
        assertTrue(service.matchesPattern(event,
                "{\"$or\":[{\"source\":[\"aws.ec2\"]},{\"source\":[\"aws.s3\"]}]}"));
    }

    @Test
    void matchesPatternTopLevelOr_secondBranchMatches() {
        Map<String, Object> event = Map.of("Source", "aws.s3", "DetailType", "Other");
        assertTrue(service.matchesPattern(event,
                "{\"$or\":[{\"source\":[\"aws.ec2\"]},{\"source\":[\"aws.s3\"]}]}"));
    }

    @Test
    void matchesPatternTopLevelOr_noBranchMatches() {
        Map<String, Object> event = Map.of("Source", "aws.rds", "DetailType", "Other");
        assertFalse(service.matchesPattern(event,
                "{\"$or\":[{\"source\":[\"aws.ec2\"]},{\"source\":[\"aws.s3\"]}]}"));
    }

    @Test
    void matchesPatternTopLevelOrCombinedWithOtherField() {
        Map<String, Object> event = Map.of("Source", "aws.ec2", "DetailType", "EC2 Instance State-change Notification");
        // source must match AND one of the detail-types must match
        assertTrue(service.matchesPattern(event,
                "{\"source\":[\"aws.ec2\"],\"$or\":[{\"detail-type\":[\"EC2 Instance State-change Notification\"]},{\"detail-type\":[\"EC2 Spot Instance Interruption Warning\"]}]}"));
        // source matches but neither detail-type matches
        assertFalse(service.matchesPattern(event,
                "{\"source\":[\"aws.ec2\"],\"$or\":[{\"detail-type\":[\"Something Else\"]},{\"detail-type\":[\"Also Wrong\"]}]}"));
    }

    @Test
    void matchesPatternDetailLevelOr_matches() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"status\":\"CONFIRMED\"}"
        );
        assertTrue(service.matchesPattern(event,
                "{\"detail\":{\"$or\":[{\"status\":[\"CONFIRMED\"]},{\"status\":[\"PENDING\"]}]}}"));
    }

    @Test
    void matchesPatternDetailLevelOr_noMatch() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"status\":\"CANCELLED\"}"
        );
        assertFalse(service.matchesPattern(event,
                "{\"detail\":{\"$or\":[{\"status\":[\"CONFIRMED\"]},{\"status\":[\"PENDING\"]}]}}"));
    }

    @Test
    void matchesPatternDetailLevelOrCombinedWithOtherField() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "Detail", "{\"status\":\"CONFIRMED\",\"region\":\"us-east-1\"}"
        );
        // region matches AND one of the statuses matches
        assertTrue(service.matchesPattern(event,
                "{\"detail\":{\"region\":[\"us-east-1\"],\"$or\":[{\"status\":[\"CONFIRMED\"]},{\"status\":[\"PENDING\"]}]}}"));
        // region matches but status doesn't
        assertFalse(service.matchesPattern(event,
                "{\"detail\":{\"region\":[\"us-east-1\"],\"$or\":[{\"status\":[\"CANCELLED\"]},{\"status\":[\"FAILED\"]}]}}"));
    }

    @Test
    void matchesPatternCombinesAccountRegionAndDetail() {
        Map<String, Object> event = Map.of(
                "Source", "my.app",
                "DetailType", "Order",
                "Detail", "{\"status\":\"CONFIRMED\"}"
        );
        assertTrue(service.matchesPattern(event,
                "{\"source\":[\"my.app\"],\"account\":[\"000000000000\"],\"region\":[\"us-east-1\"],\"detail\":{\"status\":[\"CONFIRMED\"]}}"));
        assertFalse(service.matchesPattern(event,
                "{\"source\":[\"my.app\"],\"account\":[\"999999999999\"],\"detail\":{\"status\":[\"CONFIRMED\"]}}"));
    }

    // ─────────────── Envelope region/account propagation ───────────────

    @Test
    void putEvents_envelopeRegionMatchesPutEventsCallRegion() throws Exception {
        service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                "A test rule", null, null, "eu-west-1");
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:eu-west-1:000000000000:my-queue");
        service.putTargets("my-rule", null, List.of(target), "eu-west-1");

        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}")
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, "eu-west-1");
        assertEquals(0, result.failedCount());

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(dispatcherMock).dispatch(anyString(), eq(target), json.capture(), eq("eu-west-1"), any());
        JsonNode envelope = OBJECT_MAPPER.readTree(json.getValue());
        assertEquals("eu-west-1", envelope.path("region").asString(),
                "envelope.region should reflect the PutEvents call's region, not the resolver default");
        assertEquals("000000000000", envelope.path("account").asString());
    }

    @Test
    void putEvents_envelopeRegionFromEntryWinsOverCallRegion() throws Exception {
        // Simulates the archive-replay path which stamps "Region" / "Account" on the
        // re-emitted entry from the originating event's envelope.
        service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                null, null, null, "us-west-2");
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:us-west-2:000000000000:replay-queue");
        service.putTargets("my-rule", null, List.of(target), "us-west-2");

        Map<String, Object> entry = new HashMap<>();
        entry.put("Source", "my.app");
        entry.put("DetailType", "Test");
        entry.put("Detail", "{}");
        entry.put("Region", "ap-northeast-1");
        entry.put("Account", "111111111111");

        service.putEvents(List.of(entry), "us-west-2");

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(dispatcherMock).dispatch(anyString(), eq(target), json.capture(), eq("us-west-2"), any());
        JsonNode envelope = OBJECT_MAPPER.readTree(json.getValue());
        assertEquals("ap-northeast-1", envelope.path("region").asString(),
                "entry.Region should win over the PutEvents call region");
        assertEquals("111111111111", envelope.path("account").asString(),
                "entry.Account should win over the resolver default");
    }

    @Test
    void putEvents_matchesPatternUsesCallRegionForRegionFilter() throws Exception {
        // A rule with a region-filter for the call region (eu-west-1) must match a
        // PutEvents entry that didn't supply Region — the entry should be normalized to
        // the call region before matchesPattern() sees it. Without the normalization the
        // pattern's region filter would compare against the resolver default (us-east-1)
        // and the rule would miss.
        service.putRule("region-filtered", null,
                "{\"source\":[\"my.app\"],\"region\":[\"eu-west-1\"]}",
                null, RuleState.ENABLED, null, null, null, "eu-west-1");
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:eu-west-1:000000000000:filtered-queue");
        service.putTargets("region-filtered", null, List.of(target), "eu-west-1");

        service.putEvents(List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}")), "eu-west-1");

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(dispatcherMock).dispatch(anyString(), eq(target), json.capture(), eq("eu-west-1"), any());
        JsonNode envelope = OBJECT_MAPPER.readTree(json.getValue());
        assertEquals("eu-west-1", envelope.path("region").asString(),
                "envelope and pattern matching must agree on the entry's effective region");
    }

    @Test
    void putEvents_matchesPatternRejectsWrongRegionFilterUnderNonDefaultCall() {
        // The mirror of the above: a rule whose region-filter does NOT match the call
        // region must not fire. Pre-fix, an entry without Region would default to
        // resolver-default us-east-1 in matchesPattern, accidentally satisfying a filter
        // like {"region":["us-east-1"]} even when PutEvents was called against
        // eu-west-1.
        service.putRule("default-region-filtered", null,
                "{\"source\":[\"my.app\"],\"region\":[\"us-east-1\"]}",
                null, RuleState.ENABLED, null, null, null, "eu-west-1");
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:eu-west-1:000000000000:wrong-region-queue");
        service.putTargets("default-region-filtered", null, List.of(target), "eu-west-1");

        service.putEvents(List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}")), "eu-west-1");

        verify(dispatcherMock, Mockito.never()).dispatch(any(), eq(target), any(), any(), any());
    }

    @Test
    void putEvents_envelopeDefaultsRegressionForDefaultRegionCall() throws Exception {
        // Regression: when neither the entry nor the call carries a region (callers in
        // the default region), the envelope still stamps the resolver default — same
        // behavior as before the fix.
        service.putRule("my-rule", null, "{\"source\":[\"my.app\"]}", null, RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:us-east-1:000000000000:default-queue");
        service.putTargets("my-rule", null, List.of(target), REGION);

        service.putEvents(List.of(
                Map.of("Source", "my.app", "DetailType", "Test", "Detail", "{}")), REGION);

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(dispatcherMock).dispatch(anyString(), eq(target), json.capture(), eq(REGION), any());
        JsonNode envelope = OBJECT_MAPPER.readTree(json.getValue());
        assertEquals(REGION, envelope.path("region").asString());
        assertEquals("000000000000", envelope.path("account").asString());
    }

    @Test
    void createAndDescribeApiDestination() {
        Connection conn = service.createConnection("my-conn", "test conn", "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-api-key\",\"ApiKeyValue\":\"secret\"}}",
                null, null, REGION);

        ApiDestination dest = service.createApiDestination(
                "my-dest", "description", conn.getConnectionArn(),
                "https://api.example.com/events", "POST", 10, REGION);

        assertNotNull(dest.getArn());
        assertEquals("my-dest", dest.getName());
        assertEquals("description", dest.getDescription());
        assertEquals(conn.getConnectionArn(), dest.getConnectionArn());
        assertEquals("https://api.example.com/events", dest.getInvocationEndpoint());
        assertEquals("POST", dest.getHttpMethod());
        assertEquals(10, dest.getInvocationRateLimitPerSecond());
        assertEquals(ApiDestinationState.ACTIVE, dest.getApiDestinationState());

        ApiDestination described = service.describeApiDestination("my-dest", REGION);
        assertEquals(dest.getArn(), described.getArn());
        assertEquals("my-dest", described.getName());
    }

    @Test
    void createApiDestination_validations() {
        Connection conn = service.createConnection("conn-val", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"val\"}}",
                null, null, REGION);

        // Name missing
        assertThrows(AwsException.class, () -> service.createApiDestination(
                null, "desc", conn.getConnectionArn(), "https://api.com", "POST", 5, REGION));

        // Invalid method
        assertThrows(AwsException.class, () -> service.createApiDestination(
                "dest-1", "desc", conn.getConnectionArn(), "https://api.com", "INVALID_METHOD", 5, REGION));

        // Non-existent connection
        assertThrows(AwsException.class, () -> service.createApiDestination(
                "dest-2", "desc", "arn:aws:events:us-east-1:000000000000:connection/unknown/123",
                "https://api.com", "POST", 5, REGION));

        // Duplicate name
        service.createApiDestination("dup-dest", "desc", conn.getConnectionArn(), "https://api.com", "POST", 5, REGION);
        assertThrows(AwsException.class, () -> service.createApiDestination(
                "dup-dest", "desc2", conn.getConnectionArn(), "https://api.com", "GET", 5, REGION));
    }

    @Test
    void createApiDestination_rejectsNonHttpEndpoint() {
        Connection conn = service.createConnection("conn-endpoint", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"val\"}}",
                null, null, REGION);

        for (String endpoint : List.of("ftp://example.com/x", "file:///etc/passwd", "https:///no-host",
                "https://:8080/path", "https://*.example.com/hook", "not a url")) {
            AwsException ex = assertThrows(AwsException.class, () -> service.createApiDestination(
                    "bad-endpoint", null, conn.getConnectionArn(), endpoint, "POST", null, REGION));
            assertEquals("ValidationException", ex.getErrorCode());
        }
        assertThrows(AwsException.class, () -> service.describeApiDestination("bad-endpoint", REGION));

        ApiDestination wildcardPath = service.createApiDestination("wildcard-path", null, conn.getConnectionArn(),
                "https://api.example.com/hook/*", "POST", null, REGION);
        assertEquals("https://api.example.com/hook/*", wildcardPath.getInvocationEndpoint());
    }

    @Test
    void updateApiDestination_leavesDestinationUntouchedWhenAnyFieldIsInvalid() {
        Connection conn = service.createConnection("conn-atomic", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"val\"}}",
                null, null, REGION);
        service.createApiDestination("atomic-upd", "original", conn.getConnectionArn(),
                "https://api.com/v1", "POST", null, REGION);

        assertThrows(AwsException.class, () -> service.updateApiDestination(
                "atomic-upd", "changed", null, null, "INVALID_METHOD", null, REGION));

        ApiDestination described = service.describeApiDestination("atomic-upd", REGION);
        assertEquals("original", described.getDescription());
        assertEquals("POST", described.getHttpMethod());
    }

    @Test
    void updateApiDestination_rejectsNonHttpEndpoint() {
        Connection conn = service.createConnection("conn-endpoint-upd", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"val\"}}",
                null, null, REGION);
        service.createApiDestination("endpoint-upd", null, conn.getConnectionArn(),
                "https://api.com/v1", "POST", null, REGION);

        AwsException ex = assertThrows(AwsException.class, () -> service.updateApiDestination(
                "endpoint-upd", null, null, "file:///etc/passwd", null, null, REGION));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("https://api.com/v1",
                service.describeApiDestination("endpoint-upd", REGION).getInvocationEndpoint());
    }

    @Test
    void findApiDestinationByArn_ignoresAnArnFromBeforeTheDestinationWasRecreated() {
        Connection conn = service.createConnection("conn-recreate", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"val\"}}",
                null, null, REGION);
        ApiDestination first = service.createApiDestination("recreated", null, conn.getConnectionArn(),
                "https://api.com/v1", "POST", null, REGION);
        service.deleteApiDestination("recreated", REGION);
        ApiDestination second = service.createApiDestination("recreated", null, conn.getConnectionArn(),
                "https://api.com/v2", "POST", null, REGION);

        assertNull(service.findApiDestinationByArn(first.getArn(), REGION));
        assertEquals("https://api.com/v2",
                service.findApiDestinationByArn(second.getArn(), REGION).getInvocationEndpoint());
    }

    @Test
    void restoreApiDestination_putsBackUnsetFieldsToo() {
        Connection conn = service.createConnection("conn-restore", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"val\"}}",
                null, null, REGION);
        service.createApiDestination("restored", "changed", conn.getConnectionArn(),
                "https://api.com/v2", "PUT", 5, REGION);

        service.restoreApiDestination("restored", null, conn.getConnectionArn(),
                "https://api.com/v1", "POST", null, REGION);

        ApiDestination restored = service.describeApiDestination("restored", REGION);
        assertNull(restored.getDescription());
        assertNull(restored.getInvocationRateLimitPerSecond());
        assertEquals("https://api.com/v1", restored.getInvocationEndpoint());
        assertEquals("POST", restored.getHttpMethod());
    }

    @Test
    void listApiDestinations_isSortedByName() {
        Connection conn = service.createConnection("conn-sorted", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"val\"}}",
                null, null, REGION);
        for (String name : List.of("sorted-c", "sorted-a", "sorted-b")) {
            service.createApiDestination(name, null, conn.getConnectionArn(), "https://api.com", "GET", null, REGION);
        }

        List<String> names = service.listApiDestinations("sorted-", null, REGION).stream()
                .map(ApiDestination::getName).toList();
        assertEquals(List.of("sorted-a", "sorted-b", "sorted-c"), names);
    }

    @Test
    void updateAndDeleteApiDestination() {
        Connection conn1 = service.createConnection("conn-upd1", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"k\",\"ApiKeyValue\":\"v\"}}", null, null, REGION);
        Connection conn2 = service.createConnection("conn-upd2", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"k\",\"ApiKeyValue\":\"v\"}}", null, null, REGION);

        service.createApiDestination("upd-dest", "initial", conn1.getConnectionArn(), "https://api.com/v1", "POST", 5, REGION);

        ApiDestination updated = service.updateApiDestination("upd-dest", "updated desc", conn2.getConnectionArn(),
                "https://api.com/v2", "PUT", 20, REGION);

        assertEquals("updated desc", updated.getDescription());
        assertEquals(conn2.getConnectionArn(), updated.getConnectionArn());
        assertEquals("https://api.com/v2", updated.getInvocationEndpoint());
        assertEquals("PUT", updated.getHttpMethod());
        assertEquals(20, updated.getInvocationRateLimitPerSecond());

        service.deleteApiDestination("upd-dest", REGION);
        assertThrows(AwsException.class, () -> service.describeApiDestination("upd-dest", REGION));
    }

    @Test
    void listApiDestinations() {
        Connection conn = service.createConnection("conn-list", null, "API_KEY",
                "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"k\",\"ApiKeyValue\":\"v\"}}", null, null, REGION);

        service.createApiDestination("prefix-dest-1", null, conn.getConnectionArn(), "https://api.com", "GET", null, REGION);
        service.createApiDestination("prefix-dest-2", null, conn.getConnectionArn(), "https://api.com", "GET", null, REGION);
        service.createApiDestination("other-dest", null, conn.getConnectionArn(), "https://api.com", "GET", null, REGION);

        List<ApiDestination> all = service.listApiDestinations(null, null, REGION);
        assertTrue(all.size() >= 3);

        List<ApiDestination> prefixed = service.listApiDestinations("prefix-", null, REGION);
        assertEquals(2, prefixed.size());
    }

    // ──────────────────────────── PutEvents MalformedDetail ────────────────────────────

    @Test
    void putEventsRejectsMalformedDetailWithErrorCode() {
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "s", "DetailType", "d", "Detail", "{")
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);

        assertEquals(1, result.failedCount());
        assertEquals(1, result.entries().size());
        Map<String, String> entry = result.entries().getFirst();
        assertNull(entry.get("EventId"));
        assertEquals("MalformedDetail", entry.get("ErrorCode"));
        assertNotNull(entry.get("ErrorMessage"));
    }

    @Test
    void putEventsAcceptsAnEntryAboveTheOld256KiBLimit() {
        Map<String, Object> entry = Map.of("Source", "s", "DetailType", "d",
                "Detail", "{\"value\":\"" + "x".repeat(300 * 1024) + "\"}");
        assertEquals(0, service.putEventsFromRequest(List.of(entry), REGION).failedCount());
    }

    @Test
    void putEventsRejectsAnOversizedEntryBeforePublishing() {
        Map<String, Object> entry = Map.of("Source", "s", "DetailType", "d",
                "Detail", "\"" + "x".repeat(1100 * 1024) + "\"");
        AwsException error = assertThrows(AwsException.class,
                () -> service.putEventsFromRequest(List.of(entry), REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("Total size of the entries in the request is over the limit.", error.getMessage());
    }

    @Test
    void putEventsAppliesTheSizeLimitToTheWholeBatch() {
        Map<String, Object> entry = Map.of("Source", "s", "DetailType", "d",
                "Detail", "\"" + "x".repeat(600 * 1024) + "\"");
        assertThrows(AwsException.class, () -> service.putEventsFromRequest(List.of(entry, entry), REGION));
    }

    @Test
    void putEventsCountsUtf8BytesInsteadOfCharacters() {
        Map<String, Object> entry = Map.of("Source", "s", "DetailType", "d",
                "Detail", "\"" + "界".repeat(400_000) + "\"");
        assertThrows(AwsException.class, () -> service.putEventsFromRequest(List.of(entry), REGION));
    }

    @Test
    void putEventsCountsResourcesAndExplicitTimeAtTheBoundary() {
        Map<String, Object> entry = new HashMap<>(Map.of("Source", "s", "DetailType", "d",
                "Detail", "{\"x\":\"" + "x".repeat(1_048_549) + "\"}",
                "Time", Instant.EPOCH,
                "Resources", OBJECT_MAPPER.createArrayNode().add("界").addNull()));
        assertEquals(0, service.putEventsFromRequest(List.of(entry), REGION).failedCount());
        entry.put("Resources", OBJECT_MAPPER.createArrayNode().add("界x"));
        assertThrows(AwsException.class, () -> service.putEventsFromRequest(List.of(entry), REGION));
    }

    @Test
    void putEventsMalformedDetailDoesNotBlockValidEntriesInSameBatch() {
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "good", "DetailType", "d", "Detail", "{\"ok\":true}"),
                Map.of("Source", "bad", "DetailType", "d", "Detail", "{"),
                Map.of("Source", "also-good", "DetailType", "d", "Detail", "{}")
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);

        assertEquals(1, result.failedCount());
        assertEquals(3, result.entries().size());

        assertNotNull(result.entries().get(0).get("EventId"));
        assertNull(result.entries().get(0).get("ErrorCode"));

        assertNull(result.entries().get(1).get("EventId"));
        assertEquals("MalformedDetail", result.entries().get(1).get("ErrorCode"));

        assertNotNull(result.entries().get(2).get("EventId"));
        assertNull(result.entries().get(2).get("ErrorCode"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "not json at all", "[}", "{\"key\": }", "{'single': 'quotes'}"})
    void putEventsRejectsVariousFormsOfInvalidDetailJson(String malformedDetail) {
        List<Map<String, Object>> entries = List.of(
                Map.of("Source", "s", "DetailType", "d", "Detail", malformedDetail)
        );

        EventBridgeService.PutEventsResult result = service.putEvents(entries, REGION);

        assertEquals(1, result.failedCount());
        Map<String, String> entry = result.entries().getFirst();
        assertEquals("MalformedDetail", entry.get("ErrorCode"));
        assertNull(entry.get("EventId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"   \n\t", " {}", "{\"a\":2}", " garbage", "x", "}", "{", ",", " \"unterminated", "\u0001"})
    void putEventsDeliversTheFirstObjectOfADetailAndIgnoresTheRest(String rest) {
        service.putRule("my-rule", null, "{\"detail\":{\"a\":[1]}}", null, RuleState.ENABLED,
                null, null, null, REGION);
        Target target = new Target();
        target.setId("t1");
        target.setArn("arn:aws:sqs:us-east-1:000000000000:my-queue");
        service.putTargets("my-rule", null, List.of(target), REGION);

        EventBridgeService.PutEventsResult result = service.putEvents(
                List.of(Map.of("Source", "s", "DetailType", "d", "Detail", "{\"a\":1}" + rest)), REGION);

        assertEquals(0, result.failedCount());
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(dispatcherMock).dispatch(anyString(), eq(target), json.capture(), eq(REGION), any());
        assertEquals("{\"a\":1}", OBJECT_MAPPER.readTree(json.getValue()).path("detail").toString());
    }

    @Test
    void putEventsRejectsNonObjectDetail() {
        assertMalformedDetail(service.putEvents(
                List.of(Map.of("Source", "s", "DetailType", "d",
                        "Detail", "[1,2,3]")),
                REGION));
        assertMalformedDetail(service.putEvents(
                List.of(Map.of("Source", "s", "DetailType", "d",
                        "Detail", "[1] {}")),
                REGION));
        assertMalformedDetail(service.putEvents(
                List.of(Map.of("Source", "s", "DetailType", "d",
                        "Detail", "123")),
                REGION));
    }

    private static void assertMalformedDetail(EventBridgeService.PutEventsResult r) {
        assertEquals(1, r.failedCount());
        Map<String, String> entry = r.entries().getFirst();
        assertEquals("MalformedDetail", entry.get("ErrorCode"));
        assertNull(entry.get("EventId"));
    }

    @Test
    void putEventsReportsMissingRequiredFieldsDistinctlyFromMalformedDetail() {
        EventBridgeService.PutEventsResult result = service.putEvents(
                List.of(
                        Map.of("Source", "s", "DetailType", "d"),                        // missing Detail
                        Map.of("Source", "s", "DetailType", "d", "Detail", "not json"),   // malformed Detail
                        Map.of("Source", "s", "Detail", "{}"),                           // missing DetailType
                        Map.of("DetailType", "d", "Detail", "{}")                        // missing Source
                ),
                REGION);

        assertEquals(4, result.failedCount());

        Map<String, String> missingDetail = result.entries().getFirst();
        assertEquals("InvalidArgument", missingDetail.get("ErrorCode"));
        assertEquals("Parameter Detail is not valid. Reason: Detail is a required argument.",
                missingDetail.get("ErrorMessage"));
        assertNull(missingDetail.get("EventId"));

        Map<String, String> malformedDetail = result.entries().get(1);
        assertEquals("MalformedDetail", malformedDetail.get("ErrorCode"));
        assertEquals("Detail is malformed.", malformedDetail.get("ErrorMessage"));
        assertNull(malformedDetail.get("EventId"));

        Map<String, String> missingDetailType = result.entries().get(2);
        assertEquals("InvalidArgument", missingDetailType.get("ErrorCode"));
        assertEquals("Parameter DetailType is not valid. Reason: DetailType is a required argument.",
                missingDetailType.get("ErrorMessage"));
        assertNull(missingDetailType.get("EventId"));

        Map<String, String> missingSource = result.entries().get(3);
        assertEquals("InvalidArgument", missingSource.get("ErrorCode"));
        assertEquals("Parameter Source is not valid. Reason: Source is a required argument.",
                missingSource.get("ErrorMessage"));
        assertNull(missingSource.get("EventId"));
    }

    @Test
    void putEventsReportsSourceFirstWhenMultipleRequiredFieldsAreMissing() {
        EventBridgeService.PutEventsResult result = service.putEvents(List.of(Map.of("Detail", "{}")), REGION);
        assertEquals(1, result.failedCount());
        assertEquals("Parameter Source is not valid. Reason: Source is a required argument.",
                result.entries().get(0).get("ErrorMessage"));
    }

    @Test
    void serviceEventEntryCarriesTheResourceAndAnEmptyResourcesListWithoutOne() {
        Map<String, Object> entry = EventBridgeService.serviceEventEntry("aws.ssm", "Parameter Store Change",
                "{\"operation\":\"Create\"}", "arn:aws:ssm:us-east-1:000000000000:parameter/a");

        assertEquals(Map.of("Source", "aws.ssm", "DetailType", "Parameter Store Change",
                "Detail", "{\"operation\":\"Create\"}",
                "Resources", JacksonConfig.jsonMapper().createArrayNode().add("arn:aws:ssm:us-east-1:000000000000:parameter/a"),
                "ServiceEvent", true), entry);
        assertEquals(0, ((ArrayNode) EventBridgeService.serviceEventEntry("s", "d", "{}", null).get("Resources")).size());
        assertEquals(0, ((ArrayNode) EventBridgeService.serviceEventEntry("s", "d", "{}", " ").get("Resources")).size());
    }

    @Test
    void findConnectionByArnKeepsThePlainMessageForInternalCallers() {
        String arn = "arn:aws:events:us-east-1:000000000000:connection/nope/abc";
        AwsException e = assertThrows(AwsException.class, () -> service.findConnectionByArn(arn, "us-east-1"));
        assertEquals("Connection " + arn + " does not exist.", e.getMessage());
    }

    @Test
    void storedTagsAnswersAV2ArnFromTheV2Service() {
        String arn = "arn:aws:events:us-east-1:000000000000:event-busv2/orders/abcdefghijklmnopqrstuvwxy";
        EventBridgeV2Service v2 = mock(EventBridgeV2Service.class);
        when(v2Service.isResolvable()).thenReturn(true);
        when(v2Service.get()).thenReturn(v2);
        when(v2.storedTags(arn)).thenReturn(Map.of("floci", "deny"));

        assertEquals(Map.of("floci", "deny"), service.storedTags(arn));
    }

    @Test
    void storedTagsAnswersEmptyForAV2ArnWhenV2IsDisabledOrAbsent() {
        String arn = "arn:aws:events:us-east-1:000000000000:subscriber/sub/abcdefghijklmnopqrstuvwxy";
        EventBridgeV2Service v2 = mock(EventBridgeV2Service.class);
        when(v2.isDisabled()).thenReturn(true);
        when(v2.storedTags(arn)).thenReturn(Map.of("floci", "deny"));
        when(v2Service.isResolvable()).thenReturn(true);
        when(v2Service.get()).thenReturn(v2);
        assertTrue(service.storedTags(arn).isEmpty());

        when(v2Service.isResolvable()).thenReturn(false);
        assertTrue(service.storedTags(arn).isEmpty());
    }
}
