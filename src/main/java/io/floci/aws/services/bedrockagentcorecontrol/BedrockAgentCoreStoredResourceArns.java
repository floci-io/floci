package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What IAM asks Bedrock AgentCore of the resources a request names: the tags it keeps on the resource an ARN names, in
 * the account and Region the ARN names, which the request-resources table's resource-tag keys for the type take as
 * their values ({@code aws:ResourceTag/<key>}). A runtime, a runtime endpoint, a gateway, a memory or a harness answers
 * the tags the tag routes act on for the same ARN, so a runtime's ARN with a qualifier answers the runtime's; a custom
 * browser, a custom code interpreter or a browser profile answers those its tool holds. The table asks for a consent
 * portal, a code interpreter by its name or a configuration bundle to be found, which Floci does not serve, so there
 * is nothing to find. It also asks for the memory an event is in, through the event's id, which the path of
 * {@code GetEvent} and {@code DeleteEvent} already names, their handler reading the event in that memory alone, so
 * there is nothing more to give.
 */
@ApplicationScoped
public class BedrockAgentCoreStoredResourceArns implements StoredResourceArns {

    /** The resource words of the tools whose tags AgentCore keeps with the tool, which the tag routes do not serve. */
    private static final Set<String> TOOLS = Set.of("browser-custom", "code-interpreter-custom", "browser-profile");

    private final BedrockAgentCoreTagHandler tags;
    private final BedrockAgentCoreToolsService tools;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockAgentCoreStoredResourceArns(BedrockAgentCoreTagHandler tags, BedrockAgentCoreToolsService tools,
                                              RegionResolver regionResolver) {
        this.tags = tags;
        this.tools = tools;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "bedrock-agentcore";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "bedrock-agentcore")) {
            return Map.of();
        }
        try {
            return StoredResourceArns.withEmptyValues(tagsOf(AwsArnUtils.parse(arn).region(), arn));
        } catch (AwsException expected) {
            // No resource of the caller's under the ARN, or none AgentCore keeps tags on: there are no tags to read.
            return Map.of();
        }
    }

    private Map<String, String> tagsOf(String region, String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        int slash = resource.indexOf('/');
        String family = slash < 0 ? resource : resource.substring(0, slash);
        if (!TOOLS.contains(family)) {
            return tags.listTags(region, arn);
        }
        BedrockAgentCoreArns.requireLocal(regionResolver, region, arn);
        String id = resource.substring(slash + 1);
        ObjectNode tool = switch (family) {
            case "browser-custom" -> tools.getBrowser(id, region);
            case "code-interpreter-custom" -> tools.getCodeInterpreter(id, region);
            default -> tools.getBrowserProfile(id, region);
        };
        Map<String, String> held = new LinkedHashMap<>();
        JsonNode stored = tool.get("tags");
        if (stored != null && stored.isObject()) {
            stored.properties().forEach(tag ->
                    held.put(tag.getKey(), tag.getValue().isNull() ? null : JsonNodes.asText(tag.getValue())));
        }
        return held;
    }
}
