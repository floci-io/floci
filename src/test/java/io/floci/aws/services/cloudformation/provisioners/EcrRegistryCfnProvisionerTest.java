package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecr.EcrJsonHandler;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The ECR registry types against an in-memory registry, so what a stack leaves is read back from it. */
class EcrRegistryCfnProvisionerTest {

    private static final String SCANNING = "AWS::ECR::RegistryScanningConfiguration";
    private static final String REPLICATION = "AWS::ECR::ReplicationConfiguration";
    private static final String EXCLUSION = "AWS::ECR::PullTimeUpdateExclusion";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String PRINCIPAL = "arn:aws:iam::000000000000:role/scanner";
    private static final String NO_RULES = "{\"ReplicationConfiguration\":{\"Rules\":[]}}";
    private static final String RULE = "{\"ReplicationConfiguration\":{\"Rules\":[{\"Destinations\":["
            + "{\"Region\":\"us-west-2\",\"RegistryId\":\"000000000000\"}]}]}}";

    private EcrService registry;
    private EcrRegistryCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecr().enabled()).thenReturn(true);
        registry = new EcrService(factory, mock(EcrRegistryManager.class), config, new RegionResolver(REGION, ACCOUNT));
        provisioner = new EcrRegistryCfnProvisioner(new EcrJsonHandler(registry, JacksonConfig.jsonMapper()), registry);
    }

    @Test
    void rulesTheRegistryHasAlreadyFailTheCreateAndStay() {
        provisioned(REPLICATION, RULE);

        AwsRefusals.assertRefused("AlreadyExists",
                "Resource of type 'AWS::ECR::ReplicationConfiguration' with identifier '000000000000' already exists.",
                () -> provisioned(REPLICATION, NO_RULES));

        assertEquals(1, registry.replicationRules(REGION).size());
    }

    @Test
    void anUpdateDoesNotMakeWhatSomebodyRemoved() {
        StackResource replication = provisioned(REPLICATION, RULE);
        provisioner.delete(replication, REGION);

        assertEquals("Resource of type 'AWS::ECR::ReplicationConfiguration' with identifier '000000000000' was not "
                + "found.", updated(replication, RULE).getStatusReason());

        assertEquals(List.of(), registry.replicationRules(REGION));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::ECR::RegistryScanningConfiguration | {"ScanType":"ENHANCED","Rules":[],"RegistryId":"000000000000"}
            AWS::ECR::ReplicationConfiguration \
            | {"ReplicationConfiguration":{"Rules":[{"Destinations":[{"Region":"us-west-2",\
            "RegistryId":"000000000000"}]}]},"RegistryId":"000000000000"}
            """)
    void aTemplateThatSetsTheRegistryIdIsRefusedBeforeTheRegistryChanges(String type, String properties) {
        AwsRefusals.assertRefused("InvalidRequest",
                "RegistryId is a ReadOnly property which cannot be specified in the template",
                () -> provisioned(type, properties));

        assertRegistry("BASIC", 0);
    }

    @Test
    void aRefusedUpdateDoesNotUndoTheOneBefore() {
        StackResource created = provisioned(SCANNING, "{\"ScanType\":\"BASIC\",\"Rules\":[]}");
        StackResource updated = updated(created, "{\"ScanType\":\"ENHANCED\",\"Rules\":[]}");
        provisioner.completeUpdate(updated);

        StackResource refused = updated(updated, "{\"ScanType\":\"BASIC\"}");
        assertEquals("Model validation failed (#: required key [Rules] not found)", refused.getStatusReason());
        provisioner.rollbackUpdate(refused);

        assertEquals("ENHANCED", registry.registryScanningConfiguration(REGION).getScanType());
    }

    @Test
    void aCreateThatIsRolledBackPutsBackWhatTheRegistryHad() {
        provisioned(SCANNING, "{\"ScanType\":\"ENHANCED\",\"Rules\":[]}");
        StackResource created = provisioned(SCANNING, "{\"ScanType\":\"BASIC\",\"Rules\":[]}");

        provisioner.delete(created, REGION);
        assertRegistry("ENHANCED", 0);
        CfnRollback.commitCreate(created);
        provisioner.delete(created, REGION);
        assertRegistry("BASIC", 0);
    }

    @Test
    void theLastResourceThatDeclaresTheSettingsIsTheOneThatResetsThem() {
        StackResource former = provisioned(SCANNING, "{\"ScanType\":\"ENHANCED\",\"Rules\":[]}");
        StackResource latter = provisioned(SCANNING, "{\"ScanType\":\"BASIC\",\"Rules\":[]}");
        latter.setLogicalId("Latter");
        List<StackResource> stack = List.of(former, latter);
        stack.forEach(CfnRollback::commitCreate);

        assertTrue(provisioner.isDeclaredElsewhere(former, REGION, stack));
        former.setStatus("DELETE_COMPLETE");
        assertFalse(provisioner.isDeclaredElsewhere(latter, REGION, stack));
    }

    @Test
    void anUpdateOfAStubThatIsRolledBackPutsBackWhatTheRegistryHad() {
        provisioned(SCANNING, "{\"ScanType\":\"ENHANCED\",\"Rules\":[]}");
        StackResource stub =
                ProvisionContexts.resource(SCANNING, "Thing-0123abcd", Map.of("Arn", "arn:aws:stub:::Thing"));

        provisioner.rollbackUpdate(updated(stub, "{\"ScanType\":\"BASIC\",\"Rules\":[]}"));

        assertRegistry("ENHANCED", 0);
    }

    @Test
    void anUpdateKeepsAPrincipalThatStaysAndReplacesAnother() {
        StackResource created = provisioned(EXCLUSION, exclusion(PRINCIPAL));
        assertEquals(PRINCIPAL, updated(created, exclusion(PRINCIPAL)).getPhysicalId());

        StackResource replaced = updated(created, exclusion(PRINCIPAL + "2"));
        assertEquals(PRINCIPAL + "2", replaced.getPhysicalId());
        assertEquals(List.of(PRINCIPAL, PRINCIPAL + "2"), principals());

        provisioner.completeUpdate(replaced);
        assertEquals(List.of(PRINCIPAL + "2"), principals());
    }

    @Test
    void aPrincipalTheRegistryExcludesAlreadyFailsTheCreate() {
        registry.registerPullTimeUpdateExclusion(PRINCIPAL, REGION);

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::ECR::PullTimeUpdateExclusion' with "
                + "identifier '" + PRINCIPAL + "' already exists.", () -> provisioned(EXCLUSION, exclusion(PRINCIPAL)));

        assertEquals(List.of(PRINCIPAL), principals());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            RegistryScanningConfiguration | {"ScanType":"BASIC"} \
            | Model validation failed (#: required key [Rules] not found)
            PullTimeUpdateExclusion | {} | Model validation failed (#: required key [PrincipalArn] not found)
            """)
    void aTemplateTheTypeDoesNotTakeSetsNothing(String type, String properties, String message) {
        AwsRefusals.assertRefused("InvalidRequest", message, () -> provisioned("AWS::ECR::" + type, properties));

        assertEquals("BASIC", registry.registryScanningConfiguration(REGION).getScanType());
        assertEquals(List.of(), principals());
    }

    /** A stack from before these types had a provisioner set nothing, so its delete leaves what the registry has. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::ECR::RegistryScanningConfiguration | {"ScanType":"ENHANCED","Rules":[]}
            AWS::ECR::ReplicationConfiguration | {"ReplicationConfiguration":{"Rules":[]}}
            """)
    void aStubLeavesTheRegistryAloneUntilItsNextUpdate(String type, String properties) {
        provisioned(SCANNING, "{\"ScanType\":\"ENHANCED\",\"Rules\":[]}");
        provisioned(REPLICATION, RULE);
        StackResource stub =
                ProvisionContexts.resource(type, "Thing-0123abcd", Map.of("Arn", "arn:aws:stub:::Thing"));

        provisioner.delete(stub, REGION);
        assertRegistry("ENHANCED", 1);

        provisioner.delete(type, ACCOUNT, REGION);
        StackResource made = updated(stub, properties);
        assertEquals(ACCOUNT, made.getPhysicalId());
        assertEquals(Map.of("RegistryId", ACCOUNT), publicAttributes(made));
        provisioner.delete(made, REGION);
        provisioner.delete(made, REGION);
        assertRegistry(SCANNING.equals(type) ? "BASIC" : "ENHANCED", REPLICATION.equals(type) ? 0 : 1);
    }

    private void assertRegistry(String scanType, int rules) {
        assertEquals(scanType, registry.registryScanningConfiguration(REGION).getScanType());
        assertEquals(rules, registry.replicationRules(REGION).size());
    }

    private List<String> principals() {
        return registry.listPullTimeUpdateExclusions(null, null, REGION).items();
    }

    private static Map<String, String> publicAttributes(StackResource r) {
        Map<String, String> attributes = new HashMap<>(r.getAttributes());
        attributes.keySet().removeIf(name -> name.startsWith("__Floci"));
        return attributes;
    }

    private static String exclusion(String principal) {
        return "{\"PrincipalArn\":\"" + principal + "\"}";
    }

    private StackResource provisioned(String type, String properties) {
        StackResource r = ProvisionContexts.resource(type, null, Map.of());
        provisioner.provision(r, ProvisionContexts.json(properties), ProvisionContexts.standalone(null, null));
        return r;
    }

    private StackResource updated(StackResource current, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, ProvisionContexts.json(properties),
                ProvisionContexts.standalone(current.getPhysicalId(), ProvisionContexts.json("{}")));
    }
}
