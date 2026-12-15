package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.configservice.model.ConfigRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConfigCfnProvisionerTest {

    private final AwsConfigService config = mock(AwsConfigService.class);
    private final ConfigCfnProvisioner provisioner = new ConfigCfnProvisioner(config);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void configRuleMapsCustomPolicyAndSetsAwsReferences() {
        ObjectNode props = mapper.createObjectNode()
                .put("ConfigRuleName", "tenant-isolation")
                .put("Description", "requires tenant tags");
        props.set("Scope", mapper.createObjectNode().set("ComplianceResourceTypes",
                mapper.createArrayNode().add("AWS::S3::Bucket").add("AWS::SQS::Queue")));
        ObjectNode source = mapper.createObjectNode().put("Owner", "CUSTOM_POLICY");
        source.set("SourceDetails", mapper.createArrayNode().add(mapper.createObjectNode()
                .put("EventSource", "aws.config")
                .put("MessageType", "ConfigurationItemChangeNotification")));
        source.set("CustomPolicyDetails", mapper.createObjectNode()
                .put("PolicyRuntime", "guard-2.x.x")
                .put("PolicyText", "rule tenant_isolation { true }")
                .put("EnableDebugLogDelivery", false));
        props.set("Source", source);
        ConfigRule stored = new ConfigRule("tenant-isolation", "arn:rule", "config-rule-123",
                null, null, null, null, null, "ACTIVE", null, List.of());
        when(config.putConfigRule(eq("us-east-1"), any())).thenReturn(stored);
        when(config.describeConfigRules("us-east-1", List.of())).thenReturn(List.of());
        StackResource resource = resource();

        provisioner.provision(resource, props, context());

        ArgumentCaptor<ConfigRule> desired = ArgumentCaptor.forClass(ConfigRule.class);
        verify(config).putConfigRule(eq("us-east-1"), desired.capture());
        assertEquals(List.of("AWS::S3::Bucket", "AWS::SQS::Queue"),
                desired.getValue().scope().complianceResourceTypes());
        assertEquals("CUSTOM_POLICY", desired.getValue().source().owner());
        assertEquals("guard-2.x.x", desired.getValue().source().customPolicyDetails().policyRuntime());
        assertEquals("tenant-isolation", resource.getPhysicalId());
        assertEquals("arn:rule", resource.getAttributes().get("Arn"));
        assertEquals("config-rule-123", resource.getAttributes().get("ConfigRuleId"));
    }

    @Test
    void inputParametersGivenAsInlineJsonObjectIsSerializedNotDropped() {
        ObjectNode props = mapper.createObjectNode()
                .put("ConfigRuleName", "tenant-isolation");
        props.set("Source", mapper.createObjectNode().put("Owner", "AWS")
                .put("SourceIdentifier", "S3_BUCKET_VERSIONING_ENABLED"));
        props.set("InputParameters", mapper.createObjectNode().put("minimumRetentionDays", "30"));
        ConfigRule stored = new ConfigRule("tenant-isolation", "arn:rule", "config-rule-123",
                null, null, null, null, null, "ACTIVE", null, List.of());
        when(config.putConfigRule(eq("us-east-1"), any())).thenReturn(stored);
        when(config.describeConfigRules("us-east-1", List.of())).thenReturn(List.of());
        StackResource resource = resource();

        provisioner.provision(resource, props, context());

        ArgumentCaptor<ConfigRule> desired = ArgumentCaptor.forClass(ConfigRule.class);
        verify(config).putConfigRule(eq("us-east-1"), desired.capture());
        assertEquals("{\"minimumRetentionDays\":\"30\"}", desired.getValue().inputParameters());
    }

    @Test
    void renameTracksNewRuleEvenWhenOldRuleDeleteFails() {
        ObjectNode props = mapper.createObjectNode().put("ConfigRuleName", "renamed-rule");
        props.set("Source", mapper.createObjectNode().put("Owner", "AWS")
                .put("SourceIdentifier", "S3_BUCKET_VERSIONING_ENABLED"));
        ConfigRule stored = new ConfigRule("renamed-rule", "arn:renamed", "config-rule-456",
                null, null, null, null, null, "ACTIVE", null, List.of());
        when(config.putConfigRule(eq("us-east-1"), any())).thenReturn(stored);
        when(config.describeConfigRules("us-east-1", List.of()))
                .thenReturn(List.of(new ConfigRule("old-rule", "arn:old", "config-rule-123",
                        null, null, null, null, null, "ACTIVE", null, List.of())));
        Mockito.doThrow(new RuntimeException("rule in use"))
                .when(config).deleteConfigRule("us-east-1", "old-rule");
        StackResource resource = resource();
        resource.setPhysicalId("old-rule");

        provisioner.provision(resource, props, context());

        assertEquals("renamed-rule", resource.getPhysicalId());
        assertEquals("arn:renamed", resource.getAttributes().get("Arn"));
    }

    @Test
    void configRuleWithoutSourceFailsBeforeCallingConfig() {
        ObjectNode props = mapper.createObjectNode().put("ConfigRuleName", "tenant-isolation");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, context()));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("AWS::Config::ConfigRule requires Source", failure.getMessage());
        verifyNoInteractions(config);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"Source\":{}}",
        "{\"Source\":{\"Owner\":\"SOMEONE\"}}",
        "{\"Source\":{\"Owner\":\"CUSTOM_LAMBDA\",\"SourceDetails\":[{\"MessageType\":\"Daily\"}]}}",
        "{\"Source\":{\"Owner\":\"AWS\"},\"MaximumExecutionFrequency\":\"Hourly\"}",
        "{\"Source\":{\"Owner\":\"AWS\"},\"EvaluationModes\":[{\"Mode\":\"BOTH\"}]}"})
    void configRuleOutsideTheModeledConstraintsFailsBeforeCallingConfig(String props) throws Exception {
        JsonNode template = mapper.readTree(props);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), template, context()));

        assertEquals("ValidationException", failure.getErrorCode());
        verifyNoInteractions(config);
    }

    @Test
    void configRuleViolationUsesTheConfigValidationMessage() {
        ObjectNode props = mapper.createObjectNode().put("Description", "d".repeat(257));
        props.set("Source", mapper.createObjectNode().put("Owner", "AWS"));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, context()));

        assertEquals("Invalid parameter at 'ConfigRule.Description' failed to satisfy constraint: "
                + "'Member must have length less than or equal to 256'", failure.getMessage());
        verifyNoInteractions(config);
    }

    @Test
    void scopeWithoutComplianceResourceTypesLeavesThemUnset() {
        ObjectNode props = mapper.createObjectNode().put("ConfigRuleName", "tagged-only");
        props.set("Scope", mapper.createObjectNode().put("TagKey", "env").put("TagValue", "prod"));
        props.set("Source", mapper.createObjectNode().put("Owner", "AWS")
                .put("SourceIdentifier", "REQUIRED_TAGS"));
        ConfigRule stored = new ConfigRule("tagged-only", "arn:rule", "config-rule-789",
                null, null, null, null, null, "ACTIVE", null, List.of());
        when(config.putConfigRule(eq("us-east-1"), any())).thenReturn(stored);

        provisioner.provision(resource(), props, context());

        ArgumentCaptor<ConfigRule> desired = ArgumentCaptor.forClass(ConfigRule.class);
        verify(config).putConfigRule(eq("us-east-1"), desired.capture());
        assertEquals("env", desired.getValue().scope().tagKey());
        assertNull(desired.getValue().scope().complianceResourceTypes());
    }

    @Test
    void deleteRemovesRuleByNameWithoutListingEveryRule() {
        provisioner.delete("AWS::Config::ConfigRule", "tenant-isolation", "us-east-1");

        verify(config).deleteConfigRule("us-east-1", "tenant-isolation");
        verify(config, never()).describeConfigRules(anyString(), anyList());
    }

    @Test
    void deleteToleratesRuleAlreadyGone() {
        doThrow(new AwsException("NoSuchConfigRuleException", "missing", 400))
                .when(config).deleteConfigRule("us-east-1", "missing");

        provisioner.delete("AWS::Config::ConfigRule", "missing", "us-east-1");

        verify(config).deleteConfigRule("us-east-1", "missing");
    }

    @Test
    void deletePropagatesRealFailure() {
        doThrow(new AwsException("ResourceInUseException", "remediation attached", 400))
                .when(config).deleteConfigRule("us-east-1", "in-use");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Config::ConfigRule", "in-use", "us-east-1"));

        assertEquals("ResourceInUseException", failure.getErrorCode());
    }

    private ProvisionContext context() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any(JsonNode.class))).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "111122223333", "stack");
    }

    private StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("TenantIsolation");
        resource.setResourceType("AWS::Config::ConfigRule");
        resource.setAttributes(new HashMap<>());
        return resource;
    }
}
