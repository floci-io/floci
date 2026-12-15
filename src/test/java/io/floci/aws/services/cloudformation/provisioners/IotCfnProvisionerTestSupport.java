package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.HashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the {@link IotCfnProvisioner} and CompositeAlarm unit tests share: a mocked template engine that behaves
 * like the real one for the shapes these templates use, and the resource and error factories.
 */
final class IotCfnProvisionerTestSupport {

    static final String REGION = "us-east-1";
    static final String ACCOUNT = "000000000000";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private IotCfnProvisionerTestSupport() {
    }

    static ProvisionContext ctx() {
        return ctx(null);
    }

    static ProvisionContext ctx(String priorPhysicalId) {
        return ctx(priorPhysicalId, null);
    }

    /**
     * Scalars resolve to their text, an intrinsic collapses to a {@code resolved:} marker and
     * everything else is walked in place, so a nested payload keeps its shape and scalar types.
     */
    static ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> resolveIntrinsics(inv.getArgument(0)));
        when(engine.resolveJsonAttribute(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node == null || node.isMissingNode() || node.isNull()) {
                return null;
            }
            return node.isString() ? node.asString() : node.toString();
        });
        return new ProvisionContext(engine, REGION, ACCOUNT, "my-stack", priorPhysicalId, event -> {}, priorProperties);
    }

    static JsonNode resolveIntrinsics(JsonNode node) {
        if (node == null || !node.isContainer()) {
            return node;
        }
        if (node.isArray()) {
            ArrayNode out = MAPPER.createArrayNode();
            node.forEach(item -> out.add(resolveIntrinsics(item)));
            return out;
        }
        if (node.has("Fn::GetAtt")) {
            JsonNode target = node.get("Fn::GetAtt");
            return StringNode.valueOf("resolved:" + target.get(0).asString() + "." + target.get(1).asString());
        }
        if (node.has("Ref")) {
            return StringNode.valueOf("resolved:" + node.get("Ref").asString());
        }
        ObjectNode out = MAPPER.createObjectNode();
        node.properties().iterator().forEachRemaining(field -> out.set(field.getKey(), resolveIntrinsics(field.getValue())));
        return out;
    }

    static StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    static AwsException notFound(String what) {
        return new AwsException("ResourceNotFoundException", what + " not found", 404);
    }
}
