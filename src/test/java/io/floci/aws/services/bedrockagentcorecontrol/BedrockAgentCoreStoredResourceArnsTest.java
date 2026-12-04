package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What Bedrock AgentCore gives IAM of a resource it keeps tags on: the tags of the resource its ARN reaches. */
class BedrockAgentCoreStoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String PREFIX = "arn:aws:bedrock-agentcore:" + REGION + ":" + ACCOUNT + ":";

    private final BedrockAgentCoreControlService runtimeService = mock(BedrockAgentCoreControlService.class);
    private final BedrockAgentCoreGatewayService gatewayService = mock(BedrockAgentCoreGatewayService.class);
    private final BedrockAgentCoreMemoryService memoryService = mock(BedrockAgentCoreMemoryService.class);
    private final BedrockAgentCoreHarnessRegistry harnessRegistry = mock(BedrockAgentCoreHarnessRegistry.class);
    private final BedrockAgentCoreToolsService tools = mock(BedrockAgentCoreToolsService.class);
    private final RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
    private final BedrockAgentCoreStoredResourceArns stored = new BedrockAgentCoreStoredResourceArns(
            new BedrockAgentCoreTagHandler(runtimeService, gatewayService, memoryService, harnessRegistry, resolver),
            tools, resolver);

    /**
     * A runtime, a runtime endpoint, a gateway, a memory or a harness answers the tags the tag routes act on for the
     * same ARN, a qualified runtime ARN included, a tag without a value as "".
     */
    @Test
    void eachResourceTheTagRoutesServeAnswersTheTagsTheyActOn() {
        Map<String, String> unvalued = new HashMap<>();
        unvalued.put("team", null);
        when(runtimeService.getTagsByArn(REGION, PREFIX + "runtime/agent-AbCdEfGhIj")).thenReturn(unvalued);
        when(runtimeService.getTagsByArn(REGION, PREFIX + "runtime/agent-AbCdEfGhIj:DEFAULT"))
                .thenReturn(Map.of("team", "runtime"));
        when(runtimeService.getEndpointTagsByArn(REGION, PREFIX + "runtime/agent-AbCdEfGhIj/runtime-endpoint/prod"))
                .thenReturn(Map.of("stage", "prod"));
        when(gatewayService.getTagsByArn(REGION, PREFIX + "gateway/gw-1")).thenReturn(Map.of("team", "gateway"));
        when(memoryService.getTagsByArn(REGION, PREFIX + "memory/mem-AbCdEfGhIj")).thenReturn(Map.of("team", "memory"));
        when(harnessRegistry.getTagsByArn(REGION, PREFIX + "harness/h-1")).thenReturn(Map.of("team", "harness"));

        assertEquals(Map.of("team", ""), stored.storedTags(PREFIX + "runtime/agent-AbCdEfGhIj"));
        assertEquals(Map.of("team", "runtime"), stored.storedTags(PREFIX + "runtime/agent-AbCdEfGhIj:DEFAULT"));
        assertEquals(Map.of("stage", "prod"),
                stored.storedTags(PREFIX + "runtime/agent-AbCdEfGhIj/runtime-endpoint/prod"));
        assertEquals(Map.of("team", "gateway"), stored.storedTags(PREFIX + "gateway/gw-1"));
        assertEquals(Map.of("team", "memory"), stored.storedTags(PREFIX + "memory/mem-AbCdEfGhIj"));
        assertEquals(Map.of("team", "harness"), stored.storedTags(PREFIX + "harness/h-1"));
    }

    /** A custom browser, a custom code interpreter or a browser profile answers the tags its tool holds. */
    @Test
    void eachToolAnswersTheTagsItHolds() {
        when(tools.getBrowser("web-AbCdEfGhIj", REGION)).thenReturn(tagged("team", "browser"));
        when(tools.getCodeInterpreter("calc-AbCdEfGhIj", REGION)).thenReturn(tagged("team", "interpreter"));
        when(tools.getBrowserProfile("prof-AbCdEfGhIj", REGION)).thenReturn(JsonNodeFactory.instance.objectNode());

        assertEquals(Map.of("team", "browser"), stored.storedTags(PREFIX + "browser-custom/web-AbCdEfGhIj"));
        assertEquals(Map.of("team", "interpreter"),
                stored.storedTags(PREFIX + "code-interpreter-custom/calc-AbCdEfGhIj"));
        assertEquals(Map.of(), stored.storedTags(PREFIX + "browser-profile/prof-AbCdEfGhIj"));
    }

    /**
     * The forms Floci minted before AgentCore's own ({@code agent/}, {@code agentEndpoint/}), a resource AgentCore
     * keeps no tags on, or an ARN of another service or none, answers no tags and reaches no service.
     */
    @Test
    void anArnOfAnyOtherFormAnswersNoTags() {
        for (String arn : List.of(PREFIX + "agent/0f6a2c1e:1", PREFIX + "agentEndpoint/0f6a2c1e",
                PREFIX + "workload-identity-directory/default/workload-identity/w-1",
                "arn:aws:bedrock:" + REGION + ":" + ACCOUNT + ":gateway/gw-1", "gateway/gw-1", "arn:aws")) {
            assertEquals(Map.of(), stored.storedTags(arn), arn);
        }
        verifyNoInteractions(runtimeService, gatewayService, memoryService, harnessRegistry, tools);
    }

    /** An ARN of another account, Region or partition, or one naming nothing the caller has, answers no tags. */
    @Test
    void aResourceTheCallerDoesNotHaveAnswersNoTags() {
        when(gatewayService.getTagsByArn(REGION, PREFIX + "gateway/gone"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Gateway not found: gone", 404));
        when(tools.getBrowser("gone-AbCdEfGhIj", REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "Browser not found", 404));

        assertEquals(Map.of(), stored.storedTags(PREFIX + "gateway/gone"));
        assertEquals(Map.of(), stored.storedTags(PREFIX + "browser-custom/gone-AbCdEfGhIj"));
        String foreign = PREFIX.replace(ACCOUNT, "111111111111");
        assertEquals(Map.of(), stored.storedTags(foreign + "gateway/gw-1"));
        assertEquals(Map.of(), stored.storedTags(foreign + "browser-custom/web-AbCdEfGhIj"));
        assertEquals(Map.of(), stored.storedTags(PREFIX.replace("arn:aws:", "arn:aws-cn:") + "browser-custom/web-x"));
        assertEquals(Map.of(), stored.storedTags(PREFIX.replace(REGION, "us-west-2") + "memory/mem-AbCdEfGhIj"));
    }

    private static ObjectNode tagged(String key, String value) {
        ObjectNode tool = JsonNodeFactory.instance.objectNode();
        tool.putObject("tags").put(key, value);
        return tool;
    }
}
