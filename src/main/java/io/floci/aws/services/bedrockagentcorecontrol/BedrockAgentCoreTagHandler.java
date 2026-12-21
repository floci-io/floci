package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * Tagging for AgentCore resources, dispatched from the shared {@code /tags/{resourceArn}}
 * route. All AgentCore resources share the ARN service segment {@code bedrock-agentcore},
 * so this handler further dispatches by the resource type in the ARN. AWS supports tagging
 * for runtimes, runtime endpoints, gateways, memories and harnesses, each named by the ARN its
 * own format writes, so the {@code agent/<uuid>} and {@code agentEndpoint/<uuid>} forms Floci
 * minted before it wrote AgentCore's own are refused, as no AWS resource is named that way.
 */
@ApplicationScoped
public class BedrockAgentCoreTagHandler implements TagHandler {

    private final BedrockAgentCoreControlService runtimeService;
    private final BedrockAgentCoreGatewayService gatewayService;
    private final BedrockAgentCoreMemoryService memoryService;
    private final BedrockAgentCoreHarnessRegistry harnessRegistry;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockAgentCoreTagHandler(BedrockAgentCoreControlService runtimeService,
                                      BedrockAgentCoreGatewayService gatewayService,
                                      BedrockAgentCoreMemoryService memoryService,
                                      BedrockAgentCoreHarnessRegistry harnessRegistry,
                                      RegionResolver regionResolver) {
        this.runtimeService = runtimeService;
        this.gatewayService = gatewayService;
        this.memoryService = memoryService;
        this.harnessRegistry = harnessRegistry;
        this.regionResolver = regionResolver;
    }

    @Override
    public String serviceKey() {
        return "bedrock-agentcore";
    }

    @Override
    public boolean strictTagValidation() {
        return true;
    }

    @Override
    public boolean allowEmptyTagKeys() {
        return true;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return switch (kind(region, arn)) {
            case GATEWAY -> gatewayService.getTagsByArn(region, arn);
            case MEMORY -> memoryService.getTagsByArn(region, arn);
            case RUNTIME -> runtimeService.getTagsByArn(region, arn);
            case ENDPOINT -> runtimeService.getEndpointTagsByArn(region, arn);
            case HARNESS -> harnessRegistry.getTagsByArn(region, arn);
        };
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        ResourceKind resourceKind = kind(region, arn);
        BedrockAgentCoreTagValidation.validateTagMap(tags);
        switch (resourceKind) {
            case GATEWAY -> gatewayService.tagByArn(region, arn, tags);
            case MEMORY -> memoryService.tagByArn(region, arn, tags);
            case RUNTIME -> runtimeService.tagByArn(region, arn, tags);
            case ENDPOINT -> runtimeService.tagEndpointByArn(region, arn, tags);
            case HARNESS -> harnessRegistry.tagByArn(region, arn, tags);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        switch (kind(region, arn)) {
            case GATEWAY -> gatewayService.untagByArn(region, arn, tagKeys);
            case MEMORY -> memoryService.untagByArn(region, arn, tagKeys);
            case RUNTIME -> runtimeService.untagByArn(region, arn, tagKeys);
            case ENDPOINT -> runtimeService.untagEndpointByArn(region, arn, tagKeys);
            case HARNESS -> harnessRegistry.untagByArn(region, arn, tagKeys);
        }
    }

    private enum ResourceKind { RUNTIME, ENDPOINT, GATEWAY, MEMORY, HARNESS }

    private ResourceKind kind(String region, String arn) {
        String resource = BedrockAgentCoreArns.resource(arn);
        if (resource == null) {
            throw new AwsException("ValidationException",
                    "Tagging is not supported for this AgentCore resource: " + arn, 400);
        }
        BedrockAgentCoreArns.requireLocal(regionResolver, region, arn);
        if (resource.startsWith("gateway/")) {
            return ResourceKind.GATEWAY;
        }
        if (resource.startsWith("runtime/")) {
            return resource.contains("/runtime-endpoint/") ? ResourceKind.ENDPOINT : ResourceKind.RUNTIME;
        }
        if (resource.startsWith("memory/")) {
            return ResourceKind.MEMORY;
        }
        if (resource.startsWith("harness/")) {
            return ResourceKind.HARNESS;
        }
        // Not a runtime, gateway, memory or harness → not a taggable AgentCore resource.
        throw new AwsException("ValidationException",
                "Tagging is not supported for this AgentCore resource: " + arn, 400);
    }
}
