package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.CapacityProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The ECS capacity CFN provisioner in isolation: one mocked service, no Quarkus boot.
 */
class EcsCapacityCfnProvisionerTest {

    private static final String PROVIDER_TYPE = "AWS::ECS::CapacityProvider";
    private static final String ASSOCIATIONS_TYPE = "AWS::ECS::ClusterCapacityProviderAssociations";
    private static final String ASG_ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x";

    private final EcsService ecs = mock(EcsService.class);
    private final EcsCapacityCfnProvisioner provisioner = new EcsCapacityCfnProvisioner(ecs);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx("us-east-1");
    }

    private ProvisionContext ctx(String region) {
        // Scalars only: resolve returns the node's text and resolveNode is structure-preserving,
        // which is what the engine does for templates without intrinsics.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, region, "000000000000", "my-stack");
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    @Test
    void capacityProviderUsesDeclaredName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);

        provisioner.provision(r, props, ctx());

        assertEquals("the-provider", r.getPhysicalId());
        verify(ecs).createCapacityProvider(eq("the-provider"), any(), any(), eq("us-east-1"));
    }

    @Test
    void capacityProviderWithoutNameGeneratesPhysicalName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertEquals("my-stack-Provider", r.getPhysicalId().replaceAll("-[0-9a-f]{12}$", ""));
    }

    private CapacityProvider stored(String name, String asgArn, Map<String, String> tags) {
        CapacityProvider cp = new CapacityProvider();
        cp.setName(name);
        cp.setCapacityProviderArn("arn:aws:ecs:us-east-1:000000000000:capacity-provider/" + name);
        Map<String, Object> asg = new HashMap<>();
        asg.put("autoScalingGroupArn", asgArn);
        cp.setAutoScalingGroupProvider(asg);
        cp.setTags(new HashMap<>(tags));
        return cp;
    }

    @Test
    void updateReusesTheExistingProviderInsteadOfCreatingIt() {
        // UpdateStack re-executes the resource with the physical id it already has, and
        // createCapacityProvider rejects an existing name, so this used to fail the whole update.
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of()));
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        ObjectNode asg = props.putObject("AutoScalingGroupProvider");
        asg.put("AutoScalingGroupArn", ASG_ARN);
        asg.put("ManagedDraining", "ENABLED");

        provisioner.provision(r, props, ctx());

        assertEquals("the-provider", r.getPhysicalId());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), anyString());
        ArgumentCaptor<Map<String, Object>> asgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).updateCapacityProvider(eq("the-provider"), asgCaptor.capture(), eq("us-east-1"));
        assertEquals("ENABLED", asgCaptor.getValue().get("managedDraining"));
    }

    @Test
    void aStackOutsideTheDefaultRegionUpdatesAndDeletesItsProviderInItsOwnRegion() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        CapacityProvider existing = stored("the-provider", ASG_ARN, Map.of());
        existing.setCapacityProviderArn("arn:aws:ecs:eu-west-1:000000000000:capacity-provider/the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "eu-west-1")).thenReturn(existing);
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);

        provisioner.provision(r, props, ctx("eu-west-1"));
        provisioner.delete(PROVIDER_TYPE, "the-provider", "eu-west-1");

        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), anyString());
        verify(ecs).updateCapacityProvider(eq("the-provider"), any(), eq("eu-west-1"));
        verify(ecs).deleteCapacityProvider("the-provider", "eu-west-1");
        verify(ecs, never()).findActiveCapacityProvider(anyString(), eq("us-east-1"));
    }

    @Test
    void anUnnamedProviderKeepsItsGeneratedNameAcrossUpdates() {
        // A fresh generated name on every pass created a second provider and orphaned the first.
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("my-stack-Provider-abcdef123456");
        when(ecs.findActiveCapacityProvider("my-stack-Provider-abcdef123456", "us-east-1"))
                .thenReturn(stored("my-stack-Provider-abcdef123456", null, Map.of()));

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertEquals("my-stack-Provider-abcdef123456", r.getPhysicalId());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), anyString());
        verify(ecs).updateCapacityProvider(eq("my-stack-Provider-abcdef123456"), any(), eq("us-east-1"));
    }

    @Test
    void aProviderRemovedOutOfBandIsRecreated() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1")).thenReturn(null);
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);

        provisioner.provision(r, props, ctx());

        verify(ecs).createCapacityProvider(eq("the-provider"), any(), any(), eq("us-east-1"));
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), anyString());
    }

    @Test
    void changingNameIsRejectedAsAReplacement() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "a-different-provider");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), anyString());
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), anyString());
    }

    @Test
    void changingAutoScalingGroupArnIsRejectedAsAReplacement() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of()));
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putObject("AutoScalingGroupProvider")
                .put("AutoScalingGroupArn", ASG_ARN.replace("asg-x", "asg-y"));

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), anyString());
    }

    @Test
    void updateAppliesTagChangesAndRemovesTheOnesTheTemplateDropped() {
        // updateCapacityProvider carries only the Auto Scaling settings, so a dropped tag would
        // otherwise survive the update.
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        String arn = "arn:aws:ecs:us-east-1:000000000000:capacity-provider/the-provider";
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of("keep", "1", "drop", "2")));
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);
        ArrayNode tags = props.putArray("Tags");
        tags.addObject().put("Key", "keep").put("Value", "1");

        provisioner.provision(r, props, ctx());

        verify(ecs).untagResource(arn, List.of("drop"));
        verify(ecs).tagResource(arn, Map.of("keep", "1"));
    }

    /** Greptile P1: ManagedScaling / ManagedTerminationProtection / ManagedDraining were dropped. */
    @Test
    void capacityProviderCarriesFullAutoScalingGroupProvider() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        ObjectNode asg = props.putObject("AutoScalingGroupProvider");
        asg.put("AutoScalingGroupArn", ASG_ARN);
        asg.put("ManagedTerminationProtection", "ENABLED");
        asg.put("ManagedDraining", "ENABLED");
        ObjectNode scaling = asg.putObject("ManagedScaling");
        scaling.put("Status", "ENABLED");
        scaling.put("TargetCapacity", 80);
        scaling.put("MinimumScalingStepSize", 1);
        scaling.put("MaximumScalingStepSize", 10);
        scaling.put("InstanceWarmupPeriod", 300);

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).createCapacityProvider(eq("the-provider"), captor.capture(), any(), eq("us-east-1"));
        Map<String, Object> asgProvider = captor.getValue();

        // Stored in the ECS JSON API's camelCase shape, the same one CreateCapacityProvider writes.
        assertEquals(ASG_ARN, asgProvider.get("autoScalingGroupArn"));
        assertEquals("ENABLED", asgProvider.get("managedTerminationProtection"));
        assertEquals("ENABLED", asgProvider.get("managedDraining"));
        @SuppressWarnings("unchecked")
        Map<String, Object> managedScaling = (Map<String, Object>) asgProvider.get("managedScaling");
        assertEquals("ENABLED", managedScaling.get("status"));
        assertEquals(80, managedScaling.get("targetCapacity"));
        assertEquals(1, managedScaling.get("minimumScalingStepSize"));
        assertEquals(10, managedScaling.get("maximumScalingStepSize"));
        assertEquals(300, managedScaling.get("instanceWarmupPeriod"));
    }

    /** Greptile P1: Tags were replaced with an empty map. */
    @Test
    void capacityProviderCarriesTags() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        ArrayNode tags = props.putArray("Tags");
        tags.addObject().put("Key", "env").put("Value", "prod");
        tags.addObject().put("Key", "team").put("Value", "platform");

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).createCapacityProvider(eq("the-provider"), any(), captor.capture(), eq("us-east-1"));
        assertEquals(Map.of("env", "prod", "team", "platform"), captor.getValue());
    }

    @ParameterizedTest
    @MethodSource("refusedTags")
    void tagsTheEcsApiRefusesFailTheUpdateBeforeItChangesTheProvider(Map<String, String> declared, String message) {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of()));
        ObjectNode props = mapper.createObjectNode();
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);
        ArrayNode tags = props.putArray("Tags");
        declared.forEach((key, value) -> tags.addObject().put("Key", key).put("Value", value));

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), anyString());
        verify(ecs, never()).tagResource(anyString(), any());
    }

    static Stream<Arguments> refusedTags() {
        return Stream.of(
                Arguments.of(Map.of("aws:team", "core"),
                        "Tag keys cannot start with aws:, which is reserved for AWS use."),
                Arguments.of(Map.of("team", "aws:core"),
                        "Tag values cannot start with aws:, which is reserved for AWS use."),
                Arguments.of(Map.of("k".repeat(129), "core"), "Tag keys must be between 1 and 128 characters long."),
                Arguments.of(Map.of("team", "v".repeat(257)), "Tag values can be up to 256 characters long."),
                Arguments.of(IntStream.range(0, 51).boxed().collect(Collectors.toMap(i -> "key-" + i, i -> "v")),
                        "Too many tags specified. A resource takes at most 50 tags."));
    }

    @Test
    void associationsPutProvidersAndStrategy() {
        StackResource r = resource(ASSOCIATIONS_TYPE, "Assoc");
        ObjectNode props = mapper.createObjectNode();
        props.put("Cluster", "the-cluster");
        ArrayNode providers = props.putArray("CapacityProviders");
        providers.add("the-provider");
        providers.add("FARGATE");
        ArrayNode strategy = props.putArray("DefaultCapacityProviderStrategy");
        strategy.addObject().put("CapacityProvider", "the-provider").put("Weight", 2).put("Base", 1);

        provisioner.provision(r, props, ctx());

        assertEquals("the-cluster", r.getPhysicalId());
        verify(ecs).putClusterCapacityProviders("the-cluster",
                List.of("the-provider", "FARGATE"),
                List.of(Map.of("capacityProvider", "the-provider", "weight", 2, "base", 1)),
                "us-east-1");
    }

    @Test
    void aStrategyTakesItsWeightAndBaseFromParameters() {
        ObjectNode props = mapper.createObjectNode().put("Cluster", "the-cluster");
        props.putArray("CapacityProviders").add("FARGATE");
        ObjectNode item = props.putArray("DefaultCapacityProviderStrategy").addObject()
                .put("CapacityProvider", "FARGATE");
        ObjectNode weightRef = item.putObject("Weight").put("Ref", "Weight");
        ObjectNode baseRef = item.putObject("Base").put("Ref", "Base");
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();
        when(engine.resolve(weightRef)).thenReturn("3");
        when(engine.resolve(baseRef)).thenReturn("2");

        provisioner.provision(resource(ASSOCIATIONS_TYPE, "Assoc"), props,
                new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack"));

        verify(ecs).putClusterCapacityProviders("the-cluster", List.of("FARGATE"),
                List.of(Map.of("capacityProvider", "FARGATE", "weight", 3, "base", 2)), "us-east-1");
    }

    @Test
    void unhandledTypeThrows() {
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        assertThrows(IllegalStateException.class,
                () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }

    /** Greptile P1: stack delete and rollback left the capacity provider registered. */
    @Test
    void deleteCapacityProviderDelegatesToService() {
        CapacityProvider existing = new CapacityProvider();
        existing.setName("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1")).thenReturn(existing);

        provisioner.delete(PROVIDER_TYPE, "the-provider", "us-east-1");

        verify(ecs).deleteCapacityProvider("the-provider", "us-east-1");
    }

    @Test
    void deleteCapacityProviderAlreadyGoneIsDeleteComplete() {
        when(ecs.findActiveCapacityProvider(anyString(), anyString())).thenReturn(null);

        provisioner.delete(PROVIDER_TYPE, "the-provider", "us-east-1");

        verify(ecs, never()).deleteCapacityProvider(anyString(), anyString());
    }

    /** Greptile P1: the cluster kept its associations after the stack was deleted. */
    @Test
    void deleteAssociationsDetachesProvidersFromCluster() {
        provisioner.delete(ASSOCIATIONS_TYPE, "the-cluster", "us-east-1");

        verify(ecs).putClusterCapacityProviders("the-cluster", List.of(), List.of(), "us-east-1");
    }

    @Test
    void deleteAssociationsToleratesAMissingCluster() {
        when(ecs.putClusterCapacityProviders(anyString(), anyList(), anyList(), anyString()))
                .thenThrow(new AwsException("ClusterNotFoundException", "Cluster not found: gone", 400));

        provisioner.delete(ASSOCIATIONS_TYPE, "gone", "us-east-1");
    }

    @Test
    void deleteAssociationsPropagatesOtherFailures() {
        when(ecs.putClusterCapacityProviders(anyString(), anyList(), anyList(), anyString()))
                .thenThrow(new AwsException("ServerException", "boom", 500));

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.delete(ASSOCIATIONS_TYPE, "the-cluster", "us-east-1"));
        assertEquals("ServerException", thrown.getErrorCode());
    }

    @Test
    void deleteWithoutAPhysicalIdIsANoOp() {
        provisioner.delete(PROVIDER_TYPE, null, "us-east-1");
        provisioner.delete(ASSOCIATIONS_TYPE, "  ", "us-east-1");
        verifyNoInteractions(ecs);
    }

    @Test
    void resourceTypesCoverBothCapacityTypes() {
        assertTrue(provisioner.resourceTypes().containsAll(List.of(PROVIDER_TYPE, ASSOCIATIONS_TYPE)));
        assertEquals(2, provisioner.resourceTypes().size());
    }
}
