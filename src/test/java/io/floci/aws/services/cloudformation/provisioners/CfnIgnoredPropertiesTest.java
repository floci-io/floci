package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The properties Floci accepts and does not apply: which ones the list holds, and how a stack's resource that
 * sets one is reported, or refused with {@code floci.services.cloudformation.allow-ignored-properties} off.
 */
class CfnIgnoredPropertiesTest {

    private static final String VAULT = "AWS::Backup::BackupVault";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void theListHoldsThePropertiesFlociIgnoresAndLeavesOutTheOnesItRejects() {
        assertTrue(CfnIgnoredProperties.of("AWS::S3::Bucket").contains("AccelerateConfiguration"));
        assertEquals(Set.of("AccessPolicy", "LockConfiguration", "Notifications"), CfnIgnoredProperties.of(VAULT));
        assertTrue(CfnIgnoredProperties.of("AWS::Events::EventBus").isEmpty());
        assertTrue(CfnIgnoredProperties.of("AWS::Fake::Thing").isEmpty());
    }

    @Test
    void aPropertyCountsAsSetWhenItIsPresentAndNotNull() {
        ObjectNode properties = mapper.createObjectNode().put("BackupVaultName", "vault");
        properties.putObject("Notifications");
        properties.putObject("AccessPolicy");
        properties.putNull("LockConfiguration");

        assertEquals(List.of("AccessPolicy", "Notifications"), CfnIgnoredProperties.setIn(VAULT, properties));
        assertEquals(List.of(), CfnIgnoredProperties.setIn(VAULT, null));
        assertEquals(List.of(), CfnIgnoredProperties.setIn("AWS::Fake::Thing", properties));
    }

    @Test
    void aResourceThatSetsThemIsProvisionedAndItsStatusReasonNamesThem() {
        Recording vault = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("BackupVaultName", "vault");
        properties.putObject("Notifications");
        properties.putObject("AccessPolicy");

        StackResource resource = dispatcher(vault, config(true)).provision("Vault", VAULT, properties, null,
                "us-east-1", "000000000000", "my-stack");

        assertTrue(vault.provisioned);
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("Floci does not apply these properties of AWS::Backup::BackupVault: AccessPolicy, "
                + "Notifications. They were accepted and have no effect.", resource.getStatusReason());
    }

    @Test
    void aReasonTheProvisionerGaveComesFirst() {
        ObjectNode properties = mapper.createObjectNode();
        properties.putObject("AccessPolicy");

        StackResource resource = dispatcher(new Recording("Created at once."), config(true)).provision("Vault", VAULT,
                properties, null, "us-east-1", "000000000000", "my-stack");

        assertEquals("Created at once. Floci does not apply this property of AWS::Backup::BackupVault: "
                + "AccessPolicy. It was accepted and has no effect.", resource.getStatusReason());
    }

    @Test
    void withTheSettingOffTheResourceFailsBeforeItIsProvisioned() {
        Recording vault = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("BackupVaultName", "vault");
        properties.putObject("AccessPolicy");

        StackResource resource = dispatcher(vault, config(false)).provision("Vault", VAULT, properties, null,
                "us-east-1", "000000000000", "my-stack");

        assertFalse(vault.provisioned);
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("Floci does not apply this property of AWS::Backup::BackupVault: AccessPolicy.",
                resource.getStatusReason());
        assertNull(resource.getPhysicalId());
    }

    @Test
    void withTheSettingOffAResourceThatSetsNoneIsProvisionedAsBefore() {
        Recording vault = new Recording(null);

        StackResource resource = dispatcher(vault, config(false)).provision("Vault", VAULT,
                mapper.createObjectNode().put("BackupVaultName", "vault"), null, "us-east-1", "000000000000",
                "my-stack");

        assertTrue(vault.provisioned);
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertNull(resource.getStatusReason());
    }

    @Test
    void cloudControlCreatesTheResourceWithoutNamingOrRefusingThem() {
        Recording vault = new Recording(null);
        ObjectNode properties = mapper.createObjectNode().put("BackupVaultName", "vault");
        properties.putObject("AccessPolicy");

        StackResource resource = dispatcher(vault, config(false)).provisionStandalone(VAULT, properties, "us-east-1",
                "000000000000");

        assertTrue(vault.provisioned);
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertNull(resource.getStatusReason());
    }

    private CfnResourceDispatcher dispatcher(CfnResourceProvisioner provisioner, EmulatorConfig config) {
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), config);
    }

    private static EmulatorConfig config(boolean allowIgnoredProperties) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudformation().allowIgnoredProperties()).thenReturn(allowIgnoredProperties);
        return config;
    }

    /** A provisioner of {@value #VAULT} that records whether it ran, and gives the reason it is handed, if any. */
    private static final class Recording implements CfnResourceProvisioner {
        private final String reason;
        private boolean provisioned;

        private Recording(String reason) {
            this.reason = reason;
        }

        @Override
        public Set<String> resourceTypes() {
            return Set.of(VAULT);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            provisioned = true;
            resource.setPhysicalId("vault");
            resource.setStatusReason(reason);
        }
    }
}
