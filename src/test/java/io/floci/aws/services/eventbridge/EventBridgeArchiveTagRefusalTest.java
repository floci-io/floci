package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * AWS does not tag EventBridge archives: TagResource, UntagResource and ListTagsForResource on an archive ARN, existing or
 * not, and CreateArchive with a non-empty Tags list, answer 400 UnknownOperationException "Operation is disabled in this
 * region.", and CreateArchive then creates nothing. An empty Tags list is accepted. Rules and buses tag as before.
 */
class EventBridgeArchiveTagRefusalTest {
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SOURCE = "arn:aws:events:us-east-1:000000000000:event-bus/default";
    private static final String ARCHIVE_ARN = "arn:aws:events:us-east-1:000000000000:archive/guarded";
    private static final String MISSING_ARN = "arn:aws:events:us-east-1:000000000000:archive/missing";

    private EventBridgeService service;
    private EventBridgeHandler handler;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new EventBridgeService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), MAPPER, null,
                mock(TargetDispatcher.class), mock(ReplayDispatcher.class), new ResourceGroupsTaggingService(null),
                mock(AppSyncTargetValidator.class), mock(Instance.class));
        handler = new EventBridgeHandler(service, MAPPER);
        service.createArchive("guarded", SOURCE, "d", null, 7, REGION);
    }

    @Test
    void theTagOperationsOnAnArchiveArnAreRefusedWhetherOrNotTheArchiveExists() {
        for (String arn : List.of(ARCHIVE_ARN, MISSING_ARN)) {
            assertRefused(assertThrows(AwsException.class, () -> service.tagResource(arn, Map.of("a", "b"), REGION)));
            assertRefused(assertThrows(AwsException.class, () -> service.untagResource(arn, List.of("a"), REGION)));
            assertRefused(assertThrows(AwsException.class, () -> service.listTagsForResource(arn, REGION)));
        }
        assertTrue(service.storedTags(ARCHIVE_ARN).isEmpty());
    }

    @Test
    void theHandlerAnswersTheRefusalOnTheWire() throws Exception {
        for (String action : List.of("TagResource", "UntagResource", "ListTagsForResource")) {
            try (Response response = handler.handle(action, MAPPER.readTree(
                    "{\"ResourceARN\":\"" + ARCHIVE_ARN + "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}],\"TagKeys\":[\"a\"]}"),
                    REGION)) {
                assertEquals(400, response.getStatus(), action);
                assertTrue(String.valueOf(response.getEntity()).contains("UnknownOperationException"), action);
                assertTrue(String.valueOf(response.getEntity()).contains("Operation is disabled in this region."), action);
            }
        }
    }

    @Test
    void aCreateWithATagListIsRefusedAndCreatesNothing() throws Exception {
        try (Response response = handler.handle("CreateArchive", MAPPER.readTree(
                "{\"ArchiveName\":\"tagged\",\"EventSourceArn\":\"" + SOURCE
                        + "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}]}"), REGION)) {
            assertEquals(400, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("UnknownOperationException"));
        }

        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeArchive("tagged", REGION)).getErrorCode());
    }

    @Test
    void aCreateWithAnEmptyTagListIsAccepted() throws Exception {
        try (Response response = handler.handle("CreateArchive", MAPPER.readTree(
                "{\"ArchiveName\":\"untagged\",\"EventSourceArn\":\"" + SOURCE + "\",\"Tags\":[]}"), REGION)) {
            assertEquals(200, response.getStatus());
            assertTrue(((JsonNode) response.getEntity()).has("ArchiveArn"));
        }
    }

    @Test
    void rulesAndBusesStillTag() {
        service.putRule("tagged-rule", null, null, "rate(1 minute)", RuleState.ENABLED,
                null, null, null, REGION);
        String ruleArn = "arn:aws:events:us-east-1:000000000000:rule/tagged-rule";

        service.tagResource(ruleArn, Map.of("owner", "platform"), REGION);

        assertEquals(Map.of("owner", "platform"), service.listTagsForResource(ruleArn, REGION));
    }

    private static void assertRefused(AwsException error) {
        assertEquals("UnknownOperationException", error.getErrorCode());
        assertEquals("Operation is disabled in this region.", error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }
}
