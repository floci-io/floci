package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntime;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntimeEndpoint;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.BedrockAgentCoreCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class BedrockAgentCoreRuntimeArnTest {

    private static final String REGION = "us-east-1";
    private static final String PREFIX = "arn:aws:bedrock-agentcore:us-east-1:000000000000:runtime/";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RegionResolver resolver = new RegionResolver(REGION, "000000000000");
    private final BedrockAgentCoreControlService service = new BedrockAgentCoreControlService(
            new InMemoryStorage<>(), resolver, null, new MutableClock());

    private ObjectNode artifact() {
        return mapper.createObjectNode().set("containerConfiguration",
                mapper.createObjectNode().put("containerUri", "123456789012.dkr.ecr/x:latest"));
    }

    private ObjectNode network() {
        return mapper.createObjectNode().put("networkMode", "PUBLIC");
    }

    private AgentRuntime create(String name) {
        return service.createAgentRuntime(name, artifact(), network(),
                "arn:aws:iam::000000000000:role/agent", null, null, null, null, null, REGION);
    }

    @Test
    void runtimeArnUsesTheRuntimeIdAndStaysStableAcrossVersions() {
        AgentRuntime runtime = create("versioned");
        String expected = PREFIX + runtime.getAgentRuntimeId();
        assertEquals(expected, service.arn(runtime, REGION));
        AgentRuntime updated = service.updateAgentRuntime(runtime.getAgentRuntimeId(), artifact(), network(),
                "arn:aws:iam::000000000000:role/agent", null, null, null, null, REGION);
        assertEquals(expected, service.arn(updated, REGION));
    }

    @Test
    void runtimeArnResolvesItsIdAndChecksDeletedRuntimes() {
        AgentRuntime runtime = create("lookup");
        String arn = PREFIX + runtime.getAgentRuntimeId();
        assertEquals(runtime.getAgentRuntimeId(), service.getAgentRuntimeByArn(REGION, arn).getAgentRuntimeId());
        assertTrue(service.runtimeArnExists(REGION, arn));
        service.deleteAgentRuntime(runtime.getAgentRuntimeId(), null, REGION);
        assertFalse(service.runtimeArnExists(REGION, arn));
    }

    @Test
    void missingRuntimeArnDoesNotPassTheExistenceCheck() {
        assertFalse(service.runtimeArnExists(REGION, PREFIX + "missing-AbCdEfGhIj"));
    }

    @Test
    void endpointArnIncludesItsParentAndNameIncludingDefault() {
        AgentRuntime runtime = create("endpoints");
        AgentRuntimeEndpoint endpoint = service.createEndpoint(runtime.getAgentRuntimeId(), "prod",
                null, null, null, REGION);
        assertEquals(PREFIX + runtime.getAgentRuntimeId() + "/runtime-endpoint/prod",
                service.endpointArn(runtime.getAgentRuntimeId(), endpoint, REGION));
        AgentRuntimeEndpoint defaultEndpoint = service.getEndpoint(runtime.getAgentRuntimeId(), "DEFAULT", REGION);
        assertEquals(PREFIX + runtime.getAgentRuntimeId() + "/runtime-endpoint/DEFAULT",
                service.endpointArn(runtime.getAgentRuntimeId(), defaultEndpoint, REGION));
    }

    @Test
    void endpointLookupUsesTheParentWhenNamesRepeat() {
        AgentRuntime first = create("first");
        AgentRuntime second = create("second");
        service.createEndpoint(first.getAgentRuntimeId(), "prod", null, null, null, REGION);
        service.createEndpoint(second.getAgentRuntimeId(), "prod", null, null, null, REGION);
        String arn = PREFIX + second.getAgentRuntimeId() + "/runtime-endpoint/prod";
        BedrockAgentCoreControlService.EndpointLocation located = service.findEndpointByArn(REGION, arn).orElseThrow();
        assertEquals(second.getAgentRuntimeId(), located.runtime().getAgentRuntimeId());
        assertEquals("prod", located.endpoint().getName());
        assertTrue(service.findEndpointByArn("us-west-2", arn).isEmpty());
        service.deleteEndpoint(second.getAgentRuntimeId(), "prod", null, REGION);
        assertTrue(service.findEndpointByArn(REGION, arn).isEmpty());
    }

    @Test
    void tagHandlerDispatchesRuntimeAndNestedEndpointArnsSeparately() {
        AgentRuntime runtime = create("tagged");
        service.createEndpoint(runtime.getAgentRuntimeId(), "prod", null, null, null, REGION);
        String runtimeArn = PREFIX + runtime.getAgentRuntimeId();
        String endpointArn = runtimeArn + "/runtime-endpoint/prod";
        BedrockAgentCoreTagHandler handler = new BedrockAgentCoreTagHandler(service,
                mock(BedrockAgentCoreGatewayService.class), mock(BedrockAgentCoreMemoryService.class),
                mock(BedrockAgentCoreHarnessRegistry.class), resolver);
        handler.tagResource(REGION, runtimeArn, Map.of("owner", "runtime"));
        handler.tagResource(REGION, endpointArn, Map.of("owner", "endpoint"));
        assertEquals(Map.of("owner", "runtime"), handler.listTags(REGION, runtimeArn));
        assertEquals(Map.of("owner", "endpoint"), handler.listTags(REGION, endpointArn));
        handler.untagResource(REGION, endpointArn, List.of("owner"));
        assertTrue(handler.listTags(REGION, endpointArn).isEmpty());
        assertEquals(Map.of("owner", "runtime"), handler.listTags(REGION, runtimeArn));
    }

    @Test
    void unknownLegacyRuntimeDoesNotPassExistenceValidation() {
        assertFalse(service.runtimeArnExists(REGION,
                resolver.buildArn("bedrock-agentcore", REGION, "agent/missing-uuid:1")));
    }

    /**
     * The {@code agent/<uuid>} ARN Floci minted before it wrote AgentCore's own {@code runtime/<id>} names no runtime,
     * even while the runtime it once named exists.
     */
    @Test
    void aLegacyRuntimeArnNamesNoRuntime() {
        AgentRuntime runtime = create("legacyRuntime");
        assertFalse(service.runtimeArnExists(REGION,
                resolver.buildArn("bedrock-agentcore", REGION, "agent/" + runtime.getUuid() + ":1")));
        assertTrue(service.runtimeArnExists(REGION, service.arn(runtime, REGION)));
    }

    /**
     * The tag routes and a runtime looked up by ARN refuse the {@code agent/<uuid>} and {@code agentEndpoint/<uuid>}
     * forms, which name no AWS resource, and leave the runtime and endpoint they once named as they are.
     */
    @Test
    void theTagRoutesAndTheRuntimeLookupRefuseTheLegacyForms() {
        AgentRuntime runtime = create("legacyTags");
        AgentRuntimeEndpoint endpoint = service.createEndpoint(runtime.getAgentRuntimeId(), "prod",
                null, null, null, REGION);
        String runtimeArn = resolver.buildArn("bedrock-agentcore", REGION, "agent/" + runtime.getUuid() + ":1");
        String endpointArn = resolver.buildArn("bedrock-agentcore", REGION, "agentEndpoint/" + endpoint.getUuid());
        BedrockAgentCoreTagHandler handler = new BedrockAgentCoreTagHandler(service,
                mock(BedrockAgentCoreGatewayService.class), mock(BedrockAgentCoreMemoryService.class),
                mock(BedrockAgentCoreHarnessRegistry.class), resolver);

        for (String arn : List.of(runtimeArn, endpointArn)) {
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> handler.tagResource(REGION, arn, Map.of("scope", "legacy"))).getErrorCode());
        }
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.getAgentRuntimeByArn(REGION, runtimeArn)).getErrorCode());
        assertTrue(handler.listTags(REGION, service.arn(runtime, REGION)).isEmpty());
        assertTrue(handler.listTags(REGION, service.endpointArn(runtime.getAgentRuntimeId(), endpoint, REGION))
                .isEmpty());
    }

    @Test
    void legacyEndpointLookupResolvesItsUuidAndDisappearsAfterDeletion() {
        AgentRuntime runtime = create("legacyLookup");
        AgentRuntimeEndpoint endpoint = service.createEndpoint(runtime.getAgentRuntimeId(), "prod",
                null, null, null, REGION);
        String arn = resolver.buildArn("bedrock-agentcore", REGION, "agentEndpoint/" + endpoint.getUuid());
        assertEquals(runtime.getAgentRuntimeId(), service.findEndpointByArn(REGION, arn).orElseThrow()
                .runtime().getAgentRuntimeId());
        assertTrue(service.findEndpointByArn("us-west-2", arn).isEmpty());
        service.deleteEndpoint(runtime.getAgentRuntimeId(), "prod", null, REGION);
        assertTrue(service.findEndpointByArn(REGION, arn).isEmpty());
    }

    @Test
    void cloudFormationUpdatesAnEndpointWithAPersistedLegacyPhysicalId() {
        AgentRuntime runtime = create("legacyUpdate");
        AgentRuntimeEndpoint endpoint = service.createEndpoint(runtime.getAgentRuntimeId(), "prod",
                null, "old", null, REGION);
        String arn = resolver.buildArn("bedrock-agentcore", REGION, "agentEndpoint/" + endpoint.getUuid());
        StackResource resource = new StackResource();
        resource.setLogicalId("Endpoint");
        resource.setResourceType("AWS::BedrockAgentCore::RuntimeEndpoint");
        resource.setPhysicalId(arn);
        resource.setAttributes(new HashMap<>());
        ObjectNode props = mapper.createObjectNode().put("AgentRuntimeId", runtime.getAgentRuntimeId())
                .put("Name", "prod").put("Description", "new");
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone("000000000000", REGION,
                "legacy-stack", mapper, value -> value);
        new BedrockAgentCoreCfnProvisioner(service, mock(BedrockAgentCoreMemoryService.class)).provision(
                resource, props, new ProvisionContext(engine, REGION, "000000000000", "legacy-stack", arn));
        assertEquals(service.endpointArn(runtime.getAgentRuntimeId(), endpoint, REGION), resource.getPhysicalId());
        assertEquals("new", service.getEndpoint(runtime.getAgentRuntimeId(), "prod", REGION).getDescription());
        assertEquals(2, service.getAgentRuntime(runtime.getAgentRuntimeId(), REGION).getEndpoints().size());
    }

    @Test
    void cloudFormationDeletesAnEndpointWithAPersistedLegacyPhysicalId() {
        AgentRuntime runtime = create("legacyDelete");
        AgentRuntimeEndpoint endpoint = service.createEndpoint(runtime.getAgentRuntimeId(), "prod",
                null, null, null, REGION);
        String arn = resolver.buildArn("bedrock-agentcore", REGION, "agentEndpoint/" + endpoint.getUuid());
        new BedrockAgentCoreCfnProvisioner(service, mock(BedrockAgentCoreMemoryService.class))
                .delete("AWS::BedrockAgentCore::RuntimeEndpoint", arn, REGION);
        assertThrows(AwsException.class, () -> service.getEndpoint(runtime.getAgentRuntimeId(), "prod", REGION));
    }
}
