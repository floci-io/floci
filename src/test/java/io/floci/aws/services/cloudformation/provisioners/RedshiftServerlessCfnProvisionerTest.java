package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService.NamespaceUpdateSnapshot;
import io.floci.aws.services.redshiftserverless.WorkgroupSettings;
import io.floci.aws.services.redshiftserverless.model.ConfigParameter;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.redshiftserverless.model.PricePerformanceTarget;
import io.floci.aws.services.redshiftserverless.model.RedshiftServerlessSnapshot;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Redshift Serverless CFN provisioner in isolation, against a mocked service. */
class RedshiftServerlessCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAMESPACE_TYPE = "AWS::RedshiftServerless::Namespace";
    private static final String WORKGROUP_TYPE = "AWS::RedshiftServerless::Workgroup";
    private static final String SNAPSHOT_TYPE = "AWS::RedshiftServerless::Snapshot";
    private static final String SNAPSHOT_ARN = "arn:aws:redshift-serverless:us-east-1:000000000000:snapshot/my-snap";
    private static final String GENERATED_NAME = "my-stack-myresource-12345678";
    private static final String NAMESPACE_ARN = "arn:aws:redshift-serverless:us-east-1:000000000000:namespace/ns-id";
    private static final String WORKGROUP_ARN = "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/wg-id";
    private static final String ADMIN_SECRET_ARN =
            "arn:aws:secretsmanager:us-east-1:000000000000:secret:admin-abcdef";
    private static final String ADMIN_SECRET_KEY = "arn:aws:kms:us-east-1:000000000000:key/admin-key";

    private final RedshiftServerlessService service = mock(RedshiftServerlessService.class);
    private final RedshiftServerlessCfnProvisioner provisioner = new RedshiftServerlessCfnProvisioner(service);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx(String priorPhysicalId) {
        return ctx(priorPhysicalId, null);
    }

    private ProvisionContext namedNamespaceContext(String priorPhysicalId) {
        return ctx(priorPhysicalId, mapper.createObjectNode().put("NamespaceName", priorPhysicalId));
    }

    private ProvisionContext ctx(String priorPhysicalId, JsonNode previous) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId, event -> {}, previous);
    }

    private static StackResource resource(String type, String priorPhysicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("MyResource");
        r.setResourceType(type);
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static Namespace namespace(String name) {
        Namespace namespace = new Namespace();
        namespace.setNamespaceName(name);
        namespace.setNamespaceId("ns-id");
        namespace.setNamespaceArn(NAMESPACE_ARN);
        namespace.setAdminUsername("admin");
        namespace.setDbName("dev");
        namespace.setKmsKeyId("AWS_OWNED_KMS_KEY");
        namespace.setIamRoles(new ArrayList<>(List.of("arn:aws:iam::000000000000:role/a")));
        namespace.setLogExports(new ArrayList<>(List.of("userlog")));
        namespace.setStatus("AVAILABLE");
        namespace.setCreationDate(Instant.parse("2026-10-03T00:00:00Z"));
        return namespace;
    }

    private static Workgroup workgroup(String name, String namespaceName) {
        Workgroup workgroup = new Workgroup();
        workgroup.setWorkgroupName(name);
        workgroup.setWorkgroupId("wg-id");
        workgroup.setWorkgroupArn(WORKGROUP_ARN);
        workgroup.setNamespaceName(namespaceName);
        workgroup.setBaseCapacity(32);
        workgroup.setTrackName("current");
        workgroup.setStatus("AVAILABLE");
        workgroup.setCreationDate(Instant.parse("2026-10-03T00:00:00Z"));
        workgroup.setSecurityGroupIds(new ArrayList<>(List.of("sg-1", "sg-2")));
        workgroup.setEndpoint(new Endpoint("localhost", 7100));
        workgroup.setConfigParameters(new ArrayList<>(List.of(new ConfigParameter("datestyle", "ISO, MDY"))));
        return workgroup;
    }

    @Test
    void createNamespaceSendsPropertiesAndRecordsEveryDottedAttribute() {
        when(service.createNamespace(eq("my-ns"), eq("admin"), eq("Secret123"), eq("analytics"), isNull(),
                isNull(), anyList(), anyList(), anyMap(), isNull(), isNull(), eq(REGION)))
                .thenReturn(namespace("my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("AdminUsername", "admin");
        props.put("AdminUserPassword", "Secret123");
        props.put("DbName", "analytics");
        props.putObject("Tags").put("env", "dev");
        StackResource r = resource(NAMESPACE_TYPE, null);

        provisioner.provision(r, props, ctx(null));

        assertEquals("my-ns", r.getPhysicalId());
        Map<String, String> attributes = r.getAttributes();
        assertEquals("my-ns", attributes.get("Namespace.NamespaceName"));
        assertEquals("ns-id", attributes.get("Namespace.NamespaceId"));
        assertEquals(NAMESPACE_ARN, attributes.get("Namespace.NamespaceArn"));
        assertEquals("dev", attributes.get("Namespace.DbName"));
        assertEquals("AWS_OWNED_KMS_KEY", attributes.get("Namespace.KmsKeyId"));
        assertEquals("AVAILABLE", attributes.get("Namespace.Status"));
        assertEquals("2026-10-03T00:00:00Z", attributes.get("Namespace.CreationDate"));
        assertEquals("admin", attributes.get("Namespace.AdminUsername"));
        assertEquals("arn:aws:iam::000000000000:role/a", attributes.get("Namespace.IamRoles"));
        assertEquals("userlog", attributes.get("Namespace.LogExports"));
        assertFalse(attributes.containsKey("Namespace.DefaultIamRoleArn"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.forClass(Map.class);
        verify(service).createNamespace(eq("my-ns"), eq("admin"), eq("Secret123"), eq("analytics"), isNull(),
                isNull(), anyList(), anyList(), tags.capture(), isNull(), isNull(), eq(REGION));
        assertEquals(Map.of("env", "dev"), tags.getValue());
    }

    @Test
    void namespaceRollbackRetainsSnapshotOnFailureAndRestoresAttributesOnRetry() throws Exception {
        Namespace previous = namespace("existing-ns");
        previous.setAdminUserPassword("Original123!");
        previous.setAdminPasswordSecretArn(ADMIN_SECRET_ARN);
        NamespaceUpdateSnapshot snapshot = new NamespaceUpdateSnapshot(previous, null);
        when(service.getNamespace("existing-ns", REGION)).thenReturn(previous);
        when(service.snapshotNamespaceUpdate("existing-ns", REGION)).thenReturn(snapshot);
        when(service.reconcileNamespace(eq("existing-ns"), any(), any(), any(), any(), anyList(), anyList(),
                eq(false), any(), eq(REGION))).thenReturn(namespace("existing-ns"));
        StackResource resource = resource(NAMESPACE_TYPE, "existing-ns");
        resource.getAttributes().put("Namespace.NamespaceArn", NAMESPACE_ARN);
        Map<String, String> previousAttributes = Map.copyOf(resource.getAttributes());
        provisioner.provision(resource, mapper.readTree("""
                {"NamespaceName":"existing-ns", "AdminUserPassword":"Changed123!", "ManageAdminPassword":false}
                """), namedNamespaceContext("existing-ns"));

        assertTrue(provisioner.retainsFailedUpdateState(resource));
        doThrow(new IllegalStateException("Backend unavailable")).when(service).restoreNamespaceUpdate(any(), eq(REGION));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        doNothing().when(service).restoreNamespaceUpdate(any(), eq(REGION));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(previousAttributes, resource.getAttributes());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        ArgumentCaptor<NamespaceUpdateSnapshot> restored = ArgumentCaptor.forClass(NamespaceUpdateSnapshot.class);
        verify(service, times(2)).restoreNamespaceUpdate(restored.capture(), eq(REGION));
        assertEquals("Original123!", restored.getValue().namespace().getAdminUserPassword());
        assertEquals(ADMIN_SECRET_ARN, restored.getValue().namespace().getAdminPasswordSecretArn());
    }

    @Test
    void committedNamespaceUpdateClearsRollbackSnapshot() throws Exception {
        Namespace previous = namespace("existing-ns");
        when(service.getNamespace("existing-ns", REGION)).thenReturn(previous);
        when(service.snapshotNamespaceUpdate("existing-ns", REGION))
                .thenReturn(new NamespaceUpdateSnapshot(previous, null));
        when(service.reconcileNamespace(eq("existing-ns"), any(), any(), any(), any(), anyList(), anyList(),
                eq(false), any(), eq(REGION))).thenReturn(previous);
        StackResource resource = resource(NAMESPACE_TYPE, "existing-ns");
        provisioner.provision(resource, mapper.readTree("{\"NamespaceName\":\"existing-ns\"}"),
                namedNamespaceContext("existing-ns"));

        assertTrue(provisioner.completeUpdate(resource).complete());
        provisioner.clearUpdate(resource);

        assertFalse(provisioner.retainsFailedUpdateState(resource));
        assertFalse(provisioner.rollbackUpdate(resource));
    }

    @Test
    void createNamespacePassesManagedCredentialPropertiesWithoutExposingSecretAttributes() {
        Namespace namespace = namespace("managed-ns");
        namespace.setAdminPasswordSecretArn(ADMIN_SECRET_ARN);
        namespace.setAdminPasswordSecretKmsKeyId(ADMIN_SECRET_KEY);
        when(service.createNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), anyMap(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION))).thenReturn(namespace);
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "managed-ns");
        props.put("ManageAdminPassword", true);
        props.put("AdminPasswordSecretKmsKeyId", ADMIN_SECRET_KEY);
        StackResource resource = resource(NAMESPACE_TYPE, null);

        provisioner.provision(resource, props, ctx(null));

        verify(service).createNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), anyMap(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretArn"));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretKmsKeyId"));
    }

    @Test
    void updateNamespacePassesManagedCredentialPropertiesWithoutExposingSecretAttributes() {
        Namespace namespace = namespace("managed-ns");
        namespace.setAdminPasswordSecretArn(ADMIN_SECRET_ARN);
        namespace.setAdminPasswordSecretKmsKeyId(ADMIN_SECRET_KEY);
        when(service.getNamespace("managed-ns", REGION)).thenReturn(namespace);
        when(service.reconcileNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION))).thenReturn(namespace);
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "managed-ns");
        props.put("ManageAdminPassword", true);
        props.put("AdminPasswordSecretKmsKeyId", ADMIN_SECRET_KEY);
        StackResource resource = resource(NAMESPACE_TYPE, "managed-ns");

        provisioner.provision(resource, props, namedNamespaceContext("managed-ns"));

        verify(service).reconcileNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(true), eq(ADMIN_SECRET_KEY), eq(REGION));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretArn"));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretKmsKeyId"));
    }

    @Test
    void updateNamespaceDisablesManagementWithoutExposingSecretAttributes() {
        Namespace namespace = namespace("managed-ns");
        when(service.getNamespace("managed-ns", REGION)).thenReturn(namespace);
        when(service.reconcileNamespace(eq("managed-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(false), isNull(), eq(REGION))).thenReturn(namespace);
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        StackResource resource = resource(NAMESPACE_TYPE, "managed-ns");

        ObjectNode before = mapper.createObjectNode().put("NamespaceName", "managed-ns").put("ManageAdminPassword", true);
        provisioner.provision(resource, mapper.createObjectNode().put("NamespaceName", "managed-ns"),
                ctx("managed-ns", before));

        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretArn"));
        assertFalse(resource.getAttributes().containsKey("Namespace.AdminPasswordSecretKmsKeyId"));
    }

    @Test
    void anUnnamedNamespaceGetsALowercaseGeneratedNameThatIsStableAcrossUpdates() {
        when(service.createNamespace(any(), any(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                isNull(), isNull(), eq(REGION)))
                .thenAnswer(inv -> namespace(inv.getArgument(0)));
        StackResource created = resource(NAMESPACE_TYPE, null);

        ObjectNode before = mapper.createObjectNode().put("AdminUsername", "admin");
        provisioner.provision(created, before, ctx(null));

        String generated = created.getPhysicalId();
        assertTrue(generated.startsWith("my-stack-myresource-"), generated);
        assertEquals(generated, generated.toLowerCase());

        when(service.getNamespace(generated, REGION)).thenReturn(namespace(generated));
        when(service.reconcileNamespace(eq(generated), any(), any(), eq("custom-key"), any(), anyList(), anyList(), eq(false),
                isNull(), eq(REGION)))
                .thenReturn(namespace(generated));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        StackResource updated = resource(NAMESPACE_TYPE, generated);

        ObjectNode updatedProps = before.deepCopy().put("KmsKeyId", "custom-key");
        provisioner.provision(updated, updatedProps, ctx(generated, before));

        assertEquals(generated, updated.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(updated));
        verify(service).reconcileNamespace(eq(generated), any(), any(), eq("custom-key"), any(), anyList(), anyList(), eq(false),
                isNull(), eq(REGION));

        provisioner.clearUpdate(updated);
        Namespace replacement = namespace("other-ns");
        replacement.setAdminUsername(null);
        when(service.createNamespace(eq("other-ns"), isNull(), any(), any(), any(), any(), anyList(), anyList(), anyMap(),
                isNull(), isNull(), eq(REGION))).thenReturn(replacement);
        ObjectNode replacementProps = mapper.createObjectNode().put("NamespaceName", "other-ns");
        assertEquals("admin", updated.getAttributes().get("Namespace.AdminUsername"));

        provisioner.provision(updated, replacementProps, ctx(generated, updatedProps));

        assertEquals("other-ns", updated.getPhysicalId());
        assertFalse(updated.getAttributes().containsKey("Namespace.AdminUsername"), "unset on the replacement namespace");
    }

    @Test
    void updateNamespaceUpdatesInPlaceAndRemovesTagsTheTemplateDropped() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        when(service.reconcileNamespace(eq("my-ns"), isNull(), isNull(), eq("custom-key"), isNull(), anyList(),
                anyList(), eq(false), isNull(), eq(REGION))).thenReturn(namespace("my-ns"));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of("old", "1", "keep", "2"));
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("KmsKeyId", "custom-key");
        props.putObject("Tags").put("keep", "2");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");

        provisioner.provision(r, props, namedNamespaceContext("my-ns"));

        verify(service, never()).createNamespace(any(), any(), any(), any(), any(), any(), anyList(), anyList(),
                anyMap(), any(), any(), any());
        verify(service).untagResource(NAMESPACE_ARN, List.of("old"), REGION);
        verify(service).tagResource(NAMESPACE_ARN, Map.of("keep", "2"), REGION);
        assertEquals("my-ns", r.getPhysicalId());
    }

    @Test
    void updateNamespaceRejectsADbNameChangeBecauseItIsFixedAtCreation() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("DbName", "analytics");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");

        ObjectNode before = props.deepCopy().put("DbName", "dev");
        AwsException rejected = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx("my-ns", before)));

        assertEquals("ValidationException", rejected.getErrorCode());
        verify(service, never()).reconcileNamespace(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void updateNamespaceSendsOmittedKmsKeyAndDefaultRoleAsNullSoTheServiceResetsThem() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        when(service.reconcileNamespace(eq("my-ns"), isNull(), isNull(), isNull(), isNull(), anyList(), anyList(),
                eq(false), isNull(), eq(REGION))).thenReturn(namespace("my-ns"));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        props.put("DbName", "dev");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");

        provisioner.provision(r, props, namedNamespaceContext("my-ns"));

        verify(service).reconcileNamespace(eq("my-ns"), isNull(), isNull(), isNull(), isNull(), anyList(),
                anyList(), eq(false), isNull(), eq(REGION));
    }

    @Test
    void updateNamespaceDropsTheDefaultRoleAttributeWhenTheTemplateNoLongerDeclaresIt() {
        when(service.getNamespace("my-ns", REGION)).thenReturn(namespace("my-ns"));
        when(service.reconcileNamespace(eq("my-ns"), isNull(), isNull(), isNull(), isNull(), anyList(), anyList(),
                eq(false), isNull(), eq(REGION))).thenReturn(namespace("my-ns"));
        when(service.listTagsForResource(NAMESPACE_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("NamespaceName", "my-ns");
        StackResource r = resource(NAMESPACE_TYPE, "my-ns");
        r.getAttributes().put("Namespace.DefaultIamRoleArn", "arn:aws:iam::000000000000:role/old");

        provisioner.provision(r, props, namedNamespaceContext("my-ns"));

        assertFalse(r.getAttributes().containsKey("Namespace.DefaultIamRoleArn"));
    }

    @Test
    void createWorkgroupParsesConfigParametersResolvedFromAnotherWorkgroupAttribute() {
        when(service.createWorkgroup(eq("my-wg"), eq("my-ns"), any(WorkgroupSettings.class), anyMap(), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("ConfigParameters", "[{\"ParameterKey\":\"datestyle\",\"ParameterValue\":\"ISO, MDY\"}]");

        provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null));

        ArgumentCaptor<WorkgroupSettings> settings = ArgumentCaptor.forClass(WorkgroupSettings.class);
        verify(service).createWorkgroup(eq("my-wg"), eq("my-ns"), settings.capture(), anyMap(), eq(REGION));
        assertEquals(1, settings.getValue().configParameters().size());
        assertEquals("datestyle", settings.getValue().configParameters().get(0).getParameterKey());
        assertEquals("ISO, MDY", settings.getValue().configParameters().get(0).getParameterValue());
    }

    @Test
    void createWorkgroupRejectsConfigParametersThatAreNotAList() {
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("ConfigParameters", "not-json");

        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", rejected.getErrorCode());
    }

    @Test
    void createWorkgroupMapsEveryPropertyAndRecordsTheEndpointAttributes() {
        when(service.createWorkgroup(eq("my-wg"), eq("my-ns"), any(WorkgroupSettings.class), anyMap(), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("BaseCapacity", 32);
        props.put("MaxCapacity", 64);
        props.put("EnhancedVpcRouting", false);
        props.put("PubliclyAccessible", true);
        props.put("Port", 5440);
        props.put("TrackName", "trailing");
        props.putArray("SecurityGroupIds").add("sg-1");
        props.putArray("SubnetIds").add("subnet-1");
        props.putArray("ConfigParameters").addObject()
                .put("ParameterKey", "datestyle").put("ParameterValue", "ISO, MDY");
        props.putObject("PricePerformanceTarget").put("Status", "ENABLED").put("Level", 50);
        StackResource r = resource(WORKGROUP_TYPE, null);

        provisioner.provision(r, props, ctx(null));

        ArgumentCaptor<WorkgroupSettings> settings = ArgumentCaptor.forClass(WorkgroupSettings.class);
        verify(service).createWorkgroup(eq("my-wg"), eq("my-ns"), settings.capture(), anyMap(), eq(REGION));
        WorkgroupSettings sent = settings.getValue();
        assertEquals(32, sent.baseCapacity());
        assertEquals(64, sent.maxCapacity());
        assertEquals(Boolean.FALSE, sent.enhancedVpcRouting());
        assertEquals(Boolean.TRUE, sent.publiclyAccessible());
        assertEquals(5440, sent.port());
        assertEquals("trailing", sent.trackName());
        assertEquals("datestyle", sent.configParameters().get(0).getParameterKey());
        PricePerformanceTarget target = sent.pricePerformanceTarget();
        assertEquals("ENABLED", target.getStatus());
        assertEquals(50, target.getLevel());

        assertEquals("my-wg", r.getPhysicalId());
        Map<String, String> attributes = r.getAttributes();
        assertEquals("wg-id", attributes.get("Workgroup.WorkgroupId"));
        assertEquals(WORKGROUP_ARN, attributes.get("Workgroup.WorkgroupArn"));
        assertEquals("my-ns", attributes.get("Workgroup.NamespaceName"));
        assertEquals("localhost", attributes.get("Workgroup.Endpoint.Address"));
        assertEquals("7100", attributes.get("Workgroup.Endpoint.Port"));
        assertEquals("32", attributes.get("Workgroup.BaseCapacity"));
        assertEquals("sg-1,sg-2", attributes.get("Workgroup.SecurityGroupIds"));
        assertEquals("[{\"ParameterKey\":\"datestyle\",\"ParameterValue\":\"ISO, MDY\"}]",
                attributes.get("Workgroup.ConfigParameters"));
        assertEquals("AVAILABLE", attributes.get("Workgroup.Status"));
        assertFalse(attributes.containsKey("Workgroup.MaxCapacity"), "unset on the stored workgroup");
    }

    @Test
    void updateWorkgroupUpdatesInPlaceAndRejectsANamespaceChange() {
        when(service.getWorkgroup("my-wg", REGION)).thenReturn(workgroup("my-wg", "my-ns"));
        when(service.updateWorkgroup(eq("my-wg"), any(WorkgroupSettings.class), eq(REGION)))
                .thenReturn(workgroup("my-wg", "my-ns"));
        when(service.listTagsForResource(WORKGROUP_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("BaseCapacity", 64);

        ObjectNode before = props.deepCopy().put("BaseCapacity", 32);
        provisioner.provision(resource(WORKGROUP_TYPE, "my-wg"), props, ctx("my-wg", before));

        verify(service).updateWorkgroup(eq("my-wg"), any(WorkgroupSettings.class), eq(REGION));
        verify(service, never()).createWorkgroup(any(), any(), any(), any(), any());

        ObjectNode moved = mapper.createObjectNode();
        moved.put("WorkgroupName", "my-wg");
        moved.put("NamespaceName", "other-ns");
        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, "my-wg"), moved, ctx("my-wg", props)));
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename my-wg and update the stack again.", rejected.getMessage());
        assertEquals("ValidationError", rejected.getErrorCode());
    }

    @Test
    void anUpdateThatOmitsAPropertyResetsItToTheDefaultInsteadOfKeepingTheStoredValue() {
        when(service.getWorkgroup(GENERATED_NAME, REGION)).thenReturn(workgroup(GENERATED_NAME, "my-ns"));
        when(service.updateWorkgroup(eq(GENERATED_NAME), any(WorkgroupSettings.class), eq(REGION)))
                .thenReturn(workgroup(GENERATED_NAME, "my-ns"));
        when(service.listTagsForResource(WORKGROUP_ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode().put("NamespaceName", "my-ns");
        ObjectNode before = props.deepCopy().put("BaseCapacity", 64);
        StackResource r = resource(WORKGROUP_TYPE, GENERATED_NAME);

        provisioner.provision(r, props, ctx(GENERATED_NAME, before));

        assertEquals(GENERATED_NAME, r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));

        ArgumentCaptor<WorkgroupSettings> settings = ArgumentCaptor.forClass(WorkgroupSettings.class);
        verify(service).updateWorkgroup(eq(GENERATED_NAME), settings.capture(), eq(REGION));
        WorkgroupSettings sent = settings.getValue();
        assertEquals(RedshiftServerlessService.DEFAULT_BASE_CAPACITY, sent.baseCapacity());
        assertEquals(Boolean.FALSE, sent.enhancedVpcRouting());
        assertEquals(Boolean.FALSE, sent.publiclyAccessible());
        assertEquals(RedshiftServerlessService.DEFAULT_PORT, sent.port());
        assertEquals(RedshiftServerlessService.DEFAULT_TRACK_NAME, sent.trackName());
        assertEquals("DISABLED", sent.pricePerformanceTarget().getStatus());
        assertTrue(sent.configParameters().isEmpty());
        assertTrue(sent.subnetIds().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"my-wg, other-ns,", ", other-ns,", ", other-ns, 64"})
    void workgroupReplacesWhenItsNameIsDroppedOrAnUnnamedWorkgroupMoves(
            String explicitName, String targetNamespace, Integer priorMaxCapacity) {
        String prior = explicitName == null ? GENERATED_NAME : explicitName;
        ObjectNode before = mapper.createObjectNode().put("NamespaceName", "my-ns");
        if (explicitName != null) {
            before.put("WorkgroupName", explicitName);
        }
        when(service.getWorkgroup(prior, REGION)).thenReturn(workgroup(prior, "my-ns"));
        when(service.updateWorkgroup(eq(prior), any(), eq(REGION))).thenReturn(workgroup(prior, "my-ns"));
        when(service.createWorkgroup(any(), eq(targetNamespace), any(), anyMap(), eq(REGION)))
                .thenAnswer(inv -> workgroup(inv.getArgument(0), targetNamespace));
        StackResource r = resource(WORKGROUP_TYPE, prior);
        if (priorMaxCapacity != null) {
            before.put("MaxCapacity", priorMaxCapacity);
            r.getAttributes().put("Workgroup.MaxCapacity", priorMaxCapacity.toString());
        }
        provisioner.provision(r, mapper.createObjectNode().put("NamespaceName", targetNamespace), ctx(prior, before));
        assertNotEquals(prior, r.getPhysicalId());
        assertTrue(r.getPhysicalId().startsWith("my-stack-myresource-"));
        verify(service).createWorkgroup(eq(r.getPhysicalId()), eq(targetNamespace), any(), anyMap(), eq(REGION));
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
        assertFalse(r.getAttributes().containsKey("Workgroup.MaxCapacity"), "unset on the replacement workgroup");
    }

    @ParameterizedTest
    @ValueSource(strings = {NAMESPACE_TYPE, WORKGROUP_TYPE})
    void anUnnamedDispatcherStubIsProvisionedAsANewResource(String type) {
        String stubId = "MyResource-12345678";
        StackResource r = resource(type, stubId);
        r.getAttributes().put("Arn", CfnResourceDispatcher.stubArn("us-east-1", r.getLogicalId()));
        ObjectNode props = mapper.createObjectNode();
        if (NAMESPACE_TYPE.equals(type)) {
            when(service.getNamespace(stubId, REGION)).thenThrow(new AwsException("ResourceNotFoundException", stubId, 404));
            when(service.createNamespace(any(), any(), any(), any(), any(), any(), anyList(), anyList(),
                    anyMap(), any(), any(), eq(REGION))).thenAnswer(inv -> namespace(inv.getArgument(0)));
        } else {
            props.put("NamespaceName", "my-ns");
            when(service.getWorkgroup(stubId, REGION)).thenThrow(new AwsException("ResourceNotFoundException", stubId, 404));
            when(service.createWorkgroup(any(), eq("my-ns"), any(), anyMap(), eq(REGION)))
                    .thenAnswer(inv -> workgroup(inv.getArgument(0), "my-ns"));
        }
        provisioner.provision(r, props, ctx(stubId, props));
        assertTrue(r.getPhysicalId().startsWith("my-stack-myresource-"));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aNonNumericCapacityIsAValidationError() {
        ObjectNode props = mapper.createObjectNode();
        props.put("WorkgroupName", "my-wg");
        props.put("NamespaceName", "my-ns");
        props.put("BaseCapacity", "many");

        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(WORKGROUP_TYPE, null), props, ctx(null)));

        assertEquals("ValidationException", rejected.getErrorCode());
        verify(service, never()).createWorkgroup(any(), any(), any(), any(), any());
    }

    @Test
    void deleteToleratesOnlyNotFoundAndLetsOtherFailuresReachTheStack() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(service).deleteWorkgroup("gone-wg", REGION);
        provisioner.delete(WORKGROUP_TYPE, "gone-wg", REGION);

        doThrow(new AwsException("ConflictException", "still has a workgroup", 409))
                .when(service).deleteNamespace("busy-ns", REGION);
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(NAMESPACE_TYPE, "busy-ns", REGION));
        assertEquals("ConflictException", failure.getErrorCode());

        provisioner.delete(NAMESPACE_TYPE, "ok-ns", REGION);
        verify(service).deleteNamespace("ok-ns", REGION);
    }

    @Test
    void theProvisionerServesAllThreeTypes() {
        assertEquals(Set.of(NAMESPACE_TYPE, WORKGROUP_TYPE, SNAPSHOT_TYPE), provisioner.resourceTypes());
    }

    private static RedshiftServerlessSnapshot snapshot(String name, String namespaceName, Integer retentionPeriod) {
        RedshiftServerlessSnapshot snap = new RedshiftServerlessSnapshot();
        snap.setSnapshotName(name);
        snap.setSnapshotArn(SNAPSHOT_ARN);
        snap.setNamespaceName(namespaceName);
        snap.setNamespaceArn(NAMESPACE_ARN);
        snap.setOwnerAccount("000000000000");
        snap.setAdminUsername("admin");
        snap.setKmsKeyId(ADMIN_SECRET_KEY);
        snap.setRetentionPeriod(retentionPeriod);
        snap.setStatus("AVAILABLE");
        snap.setSnapshotCreateTime(Instant.parse("2026-12-27T12:00:00Z"));
        return snap;
    }

    @Test
    void createsSnapshotAndSetsAllGetAttAttributes() {
        ObjectNode props = mapper.createObjectNode();
        props.put("SnapshotName", "my-snap");
        props.put("NamespaceName", "my-ns");
        props.put("RetentionPeriod", 7);
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "dev");

        when(service.createSnapshot(eq("my-snap"), eq("my-ns"), eq(7), eq(Map.of("env", "dev")), eq(REGION)))
                .thenReturn(snapshot("my-snap", "my-ns", 7));

        StackResource r = resource(SNAPSHOT_TYPE, null);
        provisioner.provision(r, props, ctx(null));

        assertEquals("my-snap", r.getPhysicalId());
        assertEquals("000000000000", r.getAttributes().get("OwnerAccount"));
        assertEquals("admin", r.getAttributes().get("Snapshot.AdminUsername"));
        assertEquals(ADMIN_SECRET_KEY, r.getAttributes().get("Snapshot.KmsKeyId"));
        assertEquals(NAMESPACE_ARN, r.getAttributes().get("Snapshot.NamespaceArn"));
        assertEquals("my-ns", r.getAttributes().get("Snapshot.NamespaceName"));
        assertEquals("000000000000", r.getAttributes().get("Snapshot.OwnerAccount"));
        assertEquals("7", r.getAttributes().get("Snapshot.RetentionPeriod"));
        assertEquals(SNAPSHOT_ARN, r.getAttributes().get("Snapshot.SnapshotArn"));
        assertEquals("2026-12-27T12:00:00Z", r.getAttributes().get("Snapshot.SnapshotCreateTime"));
        assertEquals("my-snap", r.getAttributes().get("Snapshot.SnapshotName"));
        assertEquals("AVAILABLE", r.getAttributes().get("Snapshot.Status"));
    }

    @Test
    void updatesSnapshotRetentionAndTagsInPlaceAndClearsDroppedRetention() {
        ObjectNode previous = mapper.createObjectNode();
        previous.put("SnapshotName", "my-snap");
        previous.put("NamespaceName", "my-ns");
        previous.put("RetentionPeriod", 7);

        ObjectNode updated = mapper.createObjectNode();
        updated.put("SnapshotName", "my-snap");
        updated.put("NamespaceName", "my-ns");
        updated.putArray("Tags").addObject().put("Key", "env").put("Value", "prod");

        when(service.updateSnapshot(eq("my-snap"), eq(-1), eq(REGION)))
                .thenReturn(snapshot("my-snap", "my-ns", null));
        when(service.listTagsForResource(SNAPSHOT_ARN, REGION)).thenReturn(Map.of("old", "tag"));

        StackResource r = resource(SNAPSHOT_TYPE, "my-snap");
        r.getAttributes().put("Snapshot.RetentionPeriod", "7");
        provisioner.provision(r, updated, ctx("my-snap", previous));

        verify(service).updateSnapshot("my-snap", -1, REGION);
        verify(service).untagResource(SNAPSHOT_ARN, List.of("old"), REGION);
        verify(service).tagResource(SNAPSHOT_ARN, Map.of("env", "prod"), REGION);
        assertFalse(r.getAttributes().containsKey("Snapshot.RetentionPeriod"));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void snapshotCreateWithoutNamespaceNameFailsValidation() {
        ObjectNode props = mapper.createObjectNode();
        props.put("SnapshotName", "my-snap");

        AwsException ex = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(SNAPSHOT_TYPE, null), props, ctx(null)));
        assertEquals("ValidationException", ex.getErrorCode());
        verify(service, never()).createSnapshot(any(), any(), any(), any(), any());
    }

    @Test
    void deleteSnapshotToleratesNotFoundAndPropagatesOtherErrors() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(service).deleteSnapshot("gone-snap", REGION);
        provisioner.delete(SNAPSHOT_TYPE, "gone-snap", REGION);

        doThrow(new AwsException("ConflictException", "busy", 409))
                .when(service).deleteSnapshot("busy-snap", REGION);
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(SNAPSHOT_TYPE, "busy-snap", REGION));
        assertEquals("ConflictException", failure.getErrorCode());
    }
}
