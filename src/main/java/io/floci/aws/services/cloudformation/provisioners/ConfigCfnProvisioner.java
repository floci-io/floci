package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.configservice.ConfigRequestShapes;
import io.floci.aws.services.configservice.model.ConfigRule;
import io.floci.aws.services.configservice.model.ConfigRuleSource;
import io.floci.aws.services.configservice.model.CustomPolicyDetails;
import io.floci.aws.services.configservice.model.EvaluationModeConfiguration;
import io.floci.aws.services.configservice.model.Scope;
import io.floci.aws.services.configservice.model.SourceDetail;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@ApplicationScoped
public class ConfigCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(ConfigCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CONFIG_RULE = "AWS::Config::ConfigRule";

    private final AwsConfigService configService;

    @Inject
    public ConfigCfnProvisioner(AwsConfigService configService) {
        this.configService = configService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CONFIG_RULE);
    }

    @Override
    public boolean rollsBackByPreviousProperties(String resourceType) {
        return CONFIG_RULE.equals(resourceType);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(props);
        if (!resolved.path("Source").isObject()) {
            throw new AwsException("ValidationError", CONFIG_RULE + " requires Source", 400);
        }
        String previousName = resource.getPhysicalId();
        String name = text(resolved, "ConfigRuleName");
        if (name == null || name.isBlank()) {
            name = previousName == null
                    ? ctx.generatePhysicalName(resource.getLogicalId(), 128, false)
                    : previousName;
        }
        ConfigRule desired = new ConfigRule(
                name, null, null, text(resolved, "Description"), scope(resolved.path("Scope")),
                source(resolved.path("Source")), inputParameters(resolved.path("InputParameters")),
                text(resolved, "MaximumExecutionFrequency"), null, null,
                evaluationModes(resolved.path("EvaluationModes")));
        ConfigRequestShapes.check("PutConfigRule",
                MAPPER.createObjectNode().set("ConfigRule", MAPPER.valueToTree(desired)));
        ConfigRule rule = configService.putConfigRule(ctx.region(), desired);
        resource.setPhysicalId(rule.configRuleName());
        resource.getAttributes().put("Arn", rule.configRuleArn());
        resource.getAttributes().put("ConfigRuleId", rule.configRuleId());
        if (previousName != null && !previousName.equals(name)) {
            try {
                deleteRule(ctx.region(), previousName);
            } catch (RuntimeException e) {
                // old rule may still be referenced elsewhere; new rule is already tracked
                LOG.warnv("Config CFN replacement cleanup of rule {0} tolerated: {1}",
                        previousName, e.getMessage());
            }
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteRule(region, physicalId);
    }

    private void deleteRule(String region, String name) {
        if (name == null) {
            return;
        }
        CfnDeletes.safeDelete("Config rule", name, () -> configService.deleteConfigRule(region, name),
                "NoSuchConfigRuleException");
    }

    private Scope scope(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        return new Scope(strings(node.path("ComplianceResourceTypes")), text(node, "TagKey"),
                text(node, "TagValue"), text(node, "ComplianceResourceId"));
    }

    private ConfigRuleSource source(JsonNode node) {
        List<SourceDetail> details = new ArrayList<>();
        JsonNode detailNodes = node.path("SourceDetails");
        if (detailNodes.isArray()) {
            for (JsonNode detail : detailNodes) {
                details.add(new SourceDetail(text(detail, "EventSource"), text(detail, "MessageType"),
                        text(detail, "MaximumExecutionFrequency")));
            }
        }
        JsonNode policy = node.path("CustomPolicyDetails");
        CustomPolicyDetails customPolicy = policy.isObject()
                ? new CustomPolicyDetails(text(policy, "PolicyRuntime"), text(policy, "PolicyText"),
                        policy.has("EnableDebugLogDelivery")
                                ? JsonNodes.asBoolean(policy.get("EnableDebugLogDelivery"), false) : null)
                : null;
        return new ConfigRuleSource(text(node, "Owner"), text(node, "SourceIdentifier"),
                details.isEmpty() ? null : details, customPolicy);
    }

    private List<EvaluationModeConfiguration> evaluationModes(JsonNode nodes) {
        if (!nodes.isArray()) {
            return null;
        }
        List<EvaluationModeConfiguration> modes = new ArrayList<>();
        nodes.forEach(node -> modes.add(new EvaluationModeConfiguration(text(node, "Mode"))));
        return modes;
    }

    private List<String> strings(JsonNode nodes) {
        if (!nodes.isArray()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        nodes.forEach(node -> values.add(JsonNodes.asText(node)));
        return values;
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private String inputParameters(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.isString() ? JsonNodes.asText(node) : node.toString();
    }
}
