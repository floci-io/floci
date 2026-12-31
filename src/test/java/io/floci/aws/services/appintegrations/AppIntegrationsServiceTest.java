package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.appintegrations.model.Application;
import io.floci.aws.services.appintegrations.model.DataIntegration;
import io.floci.aws.services.appintegrations.model.DataIntegrationAssociation;
import io.floci.aws.services.appintegrations.model.EventIntegration;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AppIntegrations domain rules that the REST layer only passes through: required members,
 * duplicate names, ARN-or-id resolution, and the partial-update semantics of the two
 * PATCH operations.
 */
class AppIntegrationsServiceTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private AppIntegrationsService service;

    @BeforeEach
    void setUp() {
        service = new AppIntegrationsService(new SharedStorageFactory(),
                new RegionResolver(REGION, "000000000000"), Clock.systemUTC());
    }

    @Test
    void createEventIntegrationBuildsTheAwsArnAndStoresTheFilterSource() {
        EventIntegration integration = service.createEventIntegration("orders", "partner events",
                eventFilter("aws.partner/example.com/1234"), "floci-bus", Map.of("team", "data"), REGION);

        assertEquals("arn:aws:app-integrations:us-east-1:000000000000:event-integration/orders",
                integration.getEventIntegrationArn());
        assertEquals("aws.partner/example.com/1234", integration.getEventFilterSource());
        assertEquals("floci-bus", integration.getEventBridgeBus());
        assertEquals("data", integration.getTags().get("team"));
    }

    @Test
    void createEventIntegrationRejectsAMissingRequiredMember() {
        AwsException noName = assertThrows(AwsException.class, () -> service.createEventIntegration(
                null, null, eventFilter("aws.partner/x"), "floci-bus", Map.of(), REGION));
        assertEquals("InvalidRequestException", noName.getErrorCode());

        AwsException noBus = assertThrows(AwsException.class, () -> service.createEventIntegration(
                "orders", null, eventFilter("aws.partner/x"), null, Map.of(), REGION));
        assertEquals("InvalidRequestException", noBus.getErrorCode());

        AwsException noFilter = assertThrows(AwsException.class, () -> service.createEventIntegration(
                "orders", null, null, "floci-bus", Map.of(), REGION));
        assertEquals("InvalidRequestException", noFilter.getErrorCode());
    }

    @Test
    void duplicateEventIntegrationNameRaisesDuplicateResource() {
        service.createEventIntegration("orders", null, eventFilter("aws.partner/x"), "bus", Map.of(), REGION);

        AwsException duplicate = assertThrows(AwsException.class, () -> service.createEventIntegration(
                "orders", null, eventFilter("aws.partner/x"), "bus", Map.of(), REGION));
        assertEquals("DuplicateResourceException", duplicate.getErrorCode());
        assertEquals(409, duplicate.getHttpStatus());
    }

    @Test
    void updateEventIntegrationLeavesAnAbsentDescriptionAlone() {
        service.createEventIntegration("orders", "first", eventFilter("aws.partner/x"), "bus", Map.of(), REGION);

        service.updateEventIntegration("orders", Optional.of("second"), REGION);
        assertEquals("second", service.getEventIntegration("orders", REGION).getDescription());

        service.updateEventIntegration("orders", Optional.empty(), REGION);
        assertEquals("second", service.getEventIntegration("orders", REGION).getDescription());
    }

    @Test
    void getMissingEventIntegrationRaisesResourceNotFound() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.getEventIntegration("nope", REGION));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void createDataIntegrationRequiresNameAndKmsKey() {
        AwsException noName = assertThrows(AwsException.class, () -> service.createDataIntegration(
                null, null, "arn:aws:kms:us-east-1:000000000000:key/abc", null, null, null, null,
                Map.of(), REGION));
        assertEquals("InvalidRequestException", noName.getErrorCode());

        AwsException noKey = assertThrows(AwsException.class, () -> service.createDataIntegration(
                "orders", null, null, null, null, null, null, Map.of(), REGION));
        assertEquals("InvalidRequestException", noKey.getErrorCode());
    }

    @Test
    void dataIntegrationResolvesByIdAndByItsOwnArn() {
        DataIntegration created = service.createDataIntegration("orders", "pull", "key/abc",
                "Salesforce://AppFlow/test", null, null, null, Map.of(), REGION);

        assertEquals(created.getId(), service.getDataIntegration(created.getId(), REGION).getId());
        assertEquals(created.getId(), service.getDataIntegration(created.getArn(), REGION).getId());

        AwsException wrongType = assertThrows(AwsException.class, () -> service.getDataIntegration(
                "arn:aws:app-integrations:us-east-1:000000000000:event-integration/orders", REGION));
        assertEquals("InvalidRequestException", wrongType.getErrorCode());
    }

    @Test
    void updateDataIntegrationAppliesOnlyThePresentMembers() {
        DataIntegration created = service.createDataIntegration("orders", "pull", "key/abc",
                null, null, null, null, Map.of(), REGION);

        service.updateDataIntegration(created.getId(), Optional.empty(), Optional.of("revised"), REGION);

        DataIntegration updated = service.getDataIntegration(created.getId(), REGION);
        assertEquals("orders", updated.getName());
        assertEquals("revised", updated.getDescription());
    }

    @Test
    void tagsAreSharedAcrossBothResourceTypesByArn() {
        EventIntegration event = service.createEventIntegration("orders", null,
                eventFilter("aws.partner/x"), "bus", Map.of("team", "data"), REGION);
        DataIntegration data = service.createDataIntegration("orders-data", null, "key/abc",
                null, null, null, null, Map.of(), REGION);

        service.tagResource(REGION, data.getArn(), Map.of("tier", "gold"));
        assertEquals("gold", service.listTags(REGION, data.getArn()).get("tier"));
        assertEquals("data", service.listTags(REGION, event.getEventIntegrationArn()).get("team"));

        service.untagResource(REGION, event.getEventIntegrationArn(), List.of("team"));
        assertTrue(service.listTags(REGION, event.getEventIntegrationArn()).isEmpty());

        AwsException unknown = assertThrows(AwsException.class, () -> service.listTags(REGION,
                "arn:aws:app-integrations:us-east-1:000000000000:data-integration/missing"));
        assertEquals("ResourceNotFoundException", unknown.getErrorCode());
    }

    /** IAM reads an integration's tags by its own ARN alone, as the tag routes find it, never another partition's. */
    @Test
    void storedTagsAnswerOnlyAnIntegrationsOwnArn() {
        EventIntegration event = service.createEventIntegration("orders", null,
                eventFilter("aws.partner/x"), "bus", Map.of("team", "data"), REGION);
        DataIntegration data = service.createDataIntegration("orders-data", null, "key/abc",
                null, null, null, null, Map.of("tier", "gold"), REGION);

        assertEquals(Map.of("team", "data"), service.storedTags(event.getEventIntegrationArn()));
        assertEquals(Map.of("tier", "gold"), service.storedTags(data.getArn()));
        assertEquals(Map.of(), service.storedTags(event.getEventIntegrationArn().replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), service.storedTags(data.getArn().replace("arn:aws:", "arn:aws-cn:")));
    }

    @Test
    void anApplicationIsCreatedOncePerTokenAndName() {
        ObjectNode request = application("crm").put("ClientToken", "token-1");
        Application created = service.createApplication(request, REGION);

        assertEquals("arn:aws:app-integrations:us-east-1:000000000000:application/" + created.getId(),
                created.getArn());
        assertEquals("STANDARD", created.getApplicationType());
        assertEquals(created.getId(), service.createApplication(application("crm").put("ClientToken", "token-1"),
                REGION).getId());
        assertCode("InvalidRequestException", () -> service.createApplication(
                application("other").put("ClientToken", "token-1"), REGION));
        assertCode("InvalidRequestException", () -> service.createApplication(
                application("crm").put("ClientToken", "token-1").put("Description", "changed"), REGION));
        assertCode("DuplicateResourceException", () -> service.createApplication(application("crm"), REGION));
        assertEquals(Optional.of(created.getArn()), service.findApplication("crm", REGION));
        assertEquals(Map.of("team", "crm"), service.storedTags(created.getArn()));
        assertEquals(Map.of(), service.storedTags(created.getArn().replace("arn:aws:", "arn:aws-cn:")));
        service.tagResource(REGION, created.getArn(), Map.of("tier", "gold"));
        assertEquals("gold", service.listTags(REGION, created.getArn()).get("tier"));
    }

    @Test
    void anApplicationPageTokenIsForItsOwnListing() {
        service.createApplication(application("crm"), REGION);
        service.createApplication(application("desk"), REGION);
        String token = service.listApplications(MAPPER.createObjectNode().put("MaxResults", 1), REGION).nextToken();

        assertEquals(1, service.listApplications(MAPPER.createObjectNode().put("NextToken", token), REGION)
                .items().size());
        assertCode("InvalidRequestException", () -> service.listApplications(
                MAPPER.createObjectNode().put("NextToken", token), "eu-west-1"));
        assertCode("InvalidRequestException", () -> service.listApplications(
                MAPPER.createObjectNode().put("NextToken", token).put("ApplicationType", "STANDARD"), REGION));
    }

    @Test
    void anApplicationIsReadByIdArnAndVersion() {
        Application created = service.createApplication(application("crm"), REGION);

        for (String identifier : List.of(created.getId(), created.getArn(), created.getId() + ":$LATEST",
                created.getArn() + ":$LATEST")) {
            assertEquals(created.getId(), service.getApplication(identifier, REGION).getId(), identifier);
        }
        assertCode("ResourceNotFoundException", () -> service.getApplication(
                created.getArn().replace("000000000000", "111111111111"), REGION));
        assertCode("InvalidRequestException", () -> service.getApplication("not-an-id", REGION));
        service.deleteApplication(created.getArn(), MAPPER.createObjectNode().put("Force", true), REGION);
        assertCode("ResourceNotFoundException", () -> service.getApplication(created.getId(), REGION));
    }

    @Test
    void anUpdateChangesOnlyTheMembersItHas() {
        Application created = service.createApplication(application("crm").put("Description", "first"), REGION);
        service.createApplication(application("other"), REGION);

        service.updateApplication(created.getId(), MAPPER.createObjectNode().put("Description", "second")
                .put("IsService", true), REGION);
        Application updated = service.getApplication(created.getId(), REGION);
        assertEquals("crm", updated.getName());
        assertEquals("SERVICE", updated.getApplicationType());
        assertEquals("second", updated.getSettings().path("Description").stringValue());
        assertTrue(updated.getSettings().has("ApplicationSourceConfig"));
        assertCode("ConflictException", () -> service.updateApplication(created.getId(),
                MAPPER.createObjectNode().put("Name", "other"), REGION));
    }

    @Test
    void anMcpServersAccessUrlIsFixed() {
        String id = service.createApplication(application("mcp").put("ApplicationType", "MCP_SERVER"), REGION).getId();
        ObjectNode moved = MAPPER.createObjectNode();
        moved.putObject("ApplicationSourceConfig").putObject("ExternalUrlConfig")
                .put("AccessUrl", "https://moved.example.com");

        assertCode("UnsupportedOperationException", () -> service.updateApplication(id, moved, REGION));
        service.updateApplication(id, MAPPER.createObjectNode().put("Description", "kept"), REGION);
    }

    @Test
    void authConfigFollowsTheRulesOfItsType() {
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:agent-AbCdEf";
        assertCode("InvalidRequestException", () -> service.createApplication(
                application("a2a").put("ApplicationType", "A2A_SERVER"), REGION));
        for (String refused : List.of(
                "{\"AuthType\":\"API_KEY\"}",
                "{\"AuthType\":\"CONNECT_JWT\",\"CredentialProviderIdentifier\":\"" + secret + "\"}",
                "{\"AuthType\":\"API_KEY\",\"CredentialProviderIdentifier\":\"" + secret
                        + "\",\"AudienceOverride\":\"agent\"}",
                "{\"AuthType\":\"CONNECT_JWT\",\"AudienceOverride\":\"https://connect.amazonaws.com\"}")) {
            ObjectNode request = application("a2a").put("ApplicationType", "A2A_SERVER");
            request.set("AuthConfig", MAPPER.readTree(refused));
            assertCode("InvalidRequestException", () -> service.createApplication(request, REGION));
        }
        ObjectNode accepted = application("a2a").put("ApplicationType", "A2A_SERVER");
        accepted.putObject("AuthConfig").put("AuthType", "API_KEY").put("CredentialProviderIdentifier", secret);
        assertEquals("A2A_SERVER", service.createApplication(accepted, REGION).getApplicationType());
    }

    @Test
    void aDataIntegrationTakesOneAssociationAndKeepsIt() {
        DataIntegration data = service.createDataIntegration("orders-data", null, "key/abc",
                null, null, null, null, Map.of(), REGION);
        DataIntegrationAssociation created = service.createDataIntegrationAssociation(data.getId(),
                association("token-1"), REGION);

        assertEquals("arn:aws:app-integrations:us-east-1:000000000000:data-integration-association/" + data.getId()
                + "/" + created.getId(), created.getArn());
        assertEquals(created.getId(), service.createDataIntegrationAssociation(data.getId(),
                association("token-1"), REGION).getId());
        assertCode("InvalidRequestException", () -> service.createDataIntegrationAssociation(data.getId(),
                association("token-2"), REGION));
        assertCode("InvalidRequestException", () -> service.deleteDataIntegration(data.getId(), REGION));

        service.tagResource(REGION, created.getArn(), Map.of("team", "data", "tier", "gold"));
        service.untagResource(REGION, created.getArn(), List.of("tier"));
        assertEquals(Map.of("team", "data"), service.listTags(REGION, created.getArn()));
        assertEquals(Map.of("team", "data"), service.storedTags(created.getArn()));
        assertEquals(Map.of(), service.storedTags(created.getArn().replace("arn:aws:", "arn:aws-cn:")));

        ObjectNode update = MAPPER.createObjectNode();
        update.putObject("ExecutionConfiguration").put("ExecutionMode", "SCHEDULED")
                .putObject("ScheduleConfiguration").put("ScheduleExpression", "rate(1 hour)");
        service.updateDataIntegrationAssociation(data.getArn(), created.getId(), update, REGION);
        assertEquals("SCHEDULED", service.listDataIntegrationAssociations(data.getId(), MAPPER.createObjectNode(),
                REGION).items().getFirst().getExecutionConfiguration().path("ExecutionMode").stringValue());
        assertCode("ResourceNotFoundException", () -> service.updateDataIntegrationAssociation(data.getId(),
                "missing", update, REGION));
    }

    private static void assertCode(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    private static ObjectNode application(String name) {
        ObjectNode request = MAPPER.createObjectNode().put("Name", name).put("Namespace", "example." + name);
        request.putObject("ApplicationSourceConfig").putObject("ExternalUrlConfig")
                .put("AccessUrl", "https://" + name + ".example.com");
        request.putObject("Tags").put("team", name);
        return request;
    }

    private static ObjectNode association(String token) {
        ObjectNode request = MAPPER.createObjectNode().put("ClientId", "client").put("ClientToken", token);
        request.putObject("ExecutionConfiguration").put("ExecutionMode", "ON_DEMAND")
                .putObject("OnDemandConfiguration").put("StartTime", "1735689600000");
        return request;
    }

    @Test
    void tagWritesAnswerTwoHundredAsTheAwsModelDoes() {
        assertEquals(200, service.tagResourceSuccessStatus());
        assertEquals(200, service.untagResourceSuccessStatus());
        assertEquals("app-integrations", service.serviceKey());
    }

    @Test
    void deleteRemovesTheIntegrationFromItsListing() {
        service.createEventIntegration("orders", null, eventFilter("aws.partner/x"), "bus", Map.of(), REGION);
        DataIntegration data = service.createDataIntegration("orders-data", null, "key/abc",
                null, null, null, null, Map.of(), REGION);

        service.deleteEventIntegration("orders", REGION);
        service.deleteDataIntegration(data.getArn(), REGION);

        assertTrue(service.listEventIntegrations(REGION).isEmpty());
        assertTrue(service.listDataIntegrations(REGION).isEmpty());
    }

    private ObjectNode eventFilter(String source) {
        ObjectNode filter = MAPPER.createObjectNode();
        filter.put("Source", source);
        return filter;
    }

    private static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        private SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                       TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(
                    fileName, ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
        }
    }
}
