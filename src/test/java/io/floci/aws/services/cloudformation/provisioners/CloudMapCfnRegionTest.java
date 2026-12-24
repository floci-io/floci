package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
class CloudMapCfnRegionTest {

    private static final String REGION = "eu-west-1";
    private static final String FOREIGN_REGION = "us-east-1";
    private static final String SNAPSHOT = "__FlociCloudMapUpdateSnapshot";
    private static final String NAMESPACE = "AWS::ServiceDiscovery::HttpNamespace";
    private static final String SERVICE = "AWS::ServiceDiscovery::Service";

    @Inject
    CloudMapService cloudMap;

    @Test
    void stackUpdatesRollbackTagsAndDeleteStayInTheStackRegion() throws Exception {
        CloudMapCfnProvisioner provisioner = new CloudMapCfnProvisioner(cloudMap);
        StackResource namespace = resource(NAMESPACE, "Namespace");
        String name = "regional-" + UUID.randomUUID();
        StackResource service = resource(SERVICE, "Service");
        try {
            provisioner.provision(namespace, props(name, null, "original"), context(null, REGION));
            provisioner.provision(service, props("api", namespace.getPhysicalId(), "original"), context(null, REGION));
            for (StackResource resource : new StackResource[]{namespace, service}) {
                String resourceName = resource == namespace ? name : "api";
                String namespaceId = resource == namespace ? null : namespace.getPhysicalId();
                assertThrows(AwsException.class, () -> provisioner.provision(resource,
                        props(resourceName, namespaceId, "foreign"), context(resource.getPhysicalId(), FOREIGN_REGION)));
                assertEquals(Map.of("owner", "original"), cloudMap.listTagsForResource(
                        resource.getAttributes().get("Arn"), REGION));
                provisioner.provision(resource, props(resourceName, namespaceId, "updated"),
                        context(resource.getPhysicalId(), REGION));
                assertEquals(REGION, JacksonConfig.jsonMapper().readTree(resource.getAttributes().get(SNAPSHOT))
                        .path("Region").stringValue());
                assertEquals(Map.of("owner", "updated"), cloudMap.listTagsForResource(
                        resource.getAttributes().get("Arn"), REGION));
                assertTrue(provisioner.rollbackUpdate(resource));
                assertEquals(Map.of("owner", "original"), cloudMap.listTagsForResource(
                        resource.getAttributes().get("Arn"), REGION));
            }
            provisioner.delete(SERVICE, service.getPhysicalId(), FOREIGN_REGION);
            assertEquals("original", cloudMap.getService(service.getPhysicalId(), REGION).getDescription());
            assertEquals("original", cloudMap.getNamespace(namespace.getPhysicalId(), REGION).getDescription());
        } finally {
            if (service.getPhysicalId() != null) {
                provisioner.delete(SERVICE, service.getPhysicalId(), REGION);
            }
            if (namespace.getPhysicalId() != null) {
                provisioner.delete(NAMESPACE, namespace.getPhysicalId(), REGION);
            }
        }
    }

    @Test
    void legacyRollbackSnapshotRecoversRegionFromTheResourceArn() throws Exception {
        CloudMapCfnProvisioner provisioner = new CloudMapCfnProvisioner(cloudMap);
        StackResource namespace = resource(NAMESPACE, "Namespace");
        String name = "legacy-" + UUID.randomUUID();
        provisioner.provision(namespace, props(name, null, "original"), context(null, REGION));
        try {
            provisioner.provision(namespace, props(name, null, "updated"), context(namespace.getPhysicalId(), REGION));
            ObjectNode snapshot = (ObjectNode) JacksonConfig.jsonMapper()
                    .readTree(namespace.getAttributes().get(SNAPSHOT));
            snapshot.remove("Region");
            namespace.getAttributes().put(SNAPSHOT, snapshot.toString());
            assertTrue(provisioner.rollbackUpdate(namespace));
            assertEquals("original", cloudMap.getNamespace(namespace.getPhysicalId(), REGION).getDescription());
            assertEquals(Map.of("owner", "original"), cloudMap.listTagsForResource(
                    namespace.getAttributes().get("Arn"), REGION));
        } finally {
            provisioner.delete(NAMESPACE, namespace.getPhysicalId(), REGION);
        }
    }

    private static StackResource resource(String type, String logicalId) {
        StackResource resource = new StackResource();
        resource.setResourceType(type);
        resource.setLogicalId(logicalId);
        return resource;
    }

    private static JsonNode props(String name, String namespaceId, String description) {
        ObjectNode props = JacksonConfig.jsonMapper().createObjectNode();
        props.put("Name", name);
        if (namespaceId != null) {
            props.put("NamespaceId", namespaceId);
        }
        props.put("Description", description);
        props.set("Tags", JacksonConfig.jsonMapper().valueToTree(
                new Object[]{Map.of("Key", "owner", "Value", description)}));
        return props;
    }

    private static ProvisionContext context(String priorPhysicalId, String region) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(invocation -> {
            JsonNode node = invocation.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(invocation -> {
            JsonNode node = invocation.getArgument(0);
            return node == null ? null : node.deepCopy();
        });
        return new ProvisionContext(engine, region, "000000000000", "regional-stack", priorPhysicalId);
    }
}
