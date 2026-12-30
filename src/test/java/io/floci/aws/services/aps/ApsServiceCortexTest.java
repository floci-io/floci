package io.floci.aws.services.aps;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.AlertManagerDefinition;
import io.floci.aws.services.aps.model.LabelSetLimit;
import io.floci.aws.services.aps.model.RuleGroupsNamespace;
import io.floci.aws.services.aps.model.WorkspaceConfiguration;
import io.floci.aws.services.iam.ServicePrincipalKeys;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsServiceCortexTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CORTEX = "http://cortex.test:9009";
    private static final String FLOCI = "http://floci.test:4566";
    private static final String TWO_GROUPS = rules("""
            groups:
              - name: first
                rules:
                  - record: job:up:sum
                    expr: sum by (job) (up)
              - name: second
                rules:
                  - alert: Down
                    expr: up == 0
            """);
    private static final String DEFINITION = encoded("""
            alertmanager_config: |
              route:
                receiver: default
              receivers:
                - name: default
                  sns_configs:
                    - topic_arn: arn:aws:sns:us-east-1:000000000000:alerts
                      sigv4:
                        region: us-east-1
            """);

    private final CortexAdminClient cortex = mock(CortexAdminClient.class);
    private ApsService service;
    private String workspaceId;
    private String tenant;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new ApsService(storageFactory, new RegionResolver(REGION, ACCOUNT),
                new ApsEndpointFormatter(false, null, "http://localhost:4566"), mock(TlsCertificateManager.class),
                cortex, () -> FLOCI);
        workspaceId = service.createWorkspace(REGION, "contents", null, null).getWorkspaceId();
        tenant = ACCOUNT + "_" + workspaceId;
        cortexStarted(1);
    }

    private void cortexStarted(long generation) {
        CortexSidecarManager.Ready ready = new CortexSidecarManager.Ready(CORTEX, generation);
        when(cortex.ready()).thenReturn(Optional.of(ready));
        when(cortex.require()).thenReturn(ready);
        when(cortex.isStarted()).thenReturn(true);
        when(cortex.writeRuntimeConfig(anyString())).thenReturn(true);
        when(cortex.deleteTenant(anyString(), anyString())).thenReturn(true);
    }

    @Test
    void aNamespaceIsHandedToCortexGroupByGroupBeforeItIsStored() {
        RuleGroupsNamespace namespace = service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS,
                null);

        assertEquals("ACTIVE", namespace.getStatus());
        ArgumentCaptor<String> groups = ArgumentCaptor.forClass(String.class);
        verify(cortex, times(2)).putRuleGroup(eq(CORTEX), eq(tenant), eq("records"), groups.capture());
        assertTrue(groups.getAllValues().get(0).startsWith("name: first\n"), groups.getAllValues().get(0));
        assertTrue(groups.getAllValues().get(1).startsWith("name: second\n"), groups.getAllValues().get(1));
    }

    @Test
    void aNamespaceCortexRefusesIsRefusedWithItsReasonAndNotKept() {
        when(cortex.putRuleGroup(CORTEX, tenant, "records", groupYaml(TWO_GROUPS, 1)))
                .thenReturn("group \"second\", rule 0, \"Down\": could not parse expression");

        AwsException e = assertThrows(AwsException.class,
                () -> service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("group \"second\", rule 0, \"Down\": could not parse expression", e.getMessage());
        // The group Cortex took before the refusal is taken back.
        verify(cortex).deleteRuleGroup(CORTEX, tenant, "records", "first");
        assertThrows(AwsException.class, () -> service.describeRuleGroupsNamespace(REGION, workspaceId, "records"));
    }

    @Test
    void aRefusalWithoutAReasonIsAMalformedNamespace() {
        when(cortex.putRuleGroup(eq(CORTEX), eq(tenant), eq("records"), anyString())).thenReturn("");

        AwsException e = assertThrows(AwsException.class,
                () -> service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null));

        assertEquals(ApsRulesFile.MALFORMED, e.getMessage());
    }

    @Test
    void aPutLeavesCortexHoldingTheNewGroupsOnly() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        when(cortex.ruleGroupNames(CORTEX, tenant, "records")).thenReturn(List.of("first", "second"));
        String onlySecond = rules("groups:\n  - name: second\n    rules: []\n");

        service.putRuleGroupsNamespace(REGION, workspaceId, "records", onlySecond);

        verify(cortex).deleteRuleGroup(CORTEX, tenant, "records", "first");
        assertEquals(onlySecond,
                service.describeRuleGroupsNamespace(REGION, workspaceId, "records").getEncodedData());
    }

    @Test
    void aPutCortexRefusesPutsBackTheGroupsItReplaced() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        String changed = rules("""
                groups:
                  - name: first
                    rules: []
                  - name: third
                    rules: []
                """);
        when(cortex.putRuleGroup(CORTEX, tenant, "records", groupYaml(changed, 1))).thenReturn("refused");

        assertThrows(AwsException.class,
                () -> service.putRuleGroupsNamespace(REGION, workspaceId, "records", changed));

        // "first" goes back to the stored version, which Cortex had taken at the create.
        verify(cortex, times(2)).putRuleGroup(CORTEX, tenant, "records", groupYaml(TWO_GROUPS, 0));
        assertEquals(TWO_GROUPS, service.describeRuleGroupsNamespace(REGION, workspaceId, "records").getEncodedData());
    }

    @Test
    void withoutACortexANamespaceIsStoredAndHandedToTheNextOneStarted() {
        when(cortex.ready()).thenReturn(Optional.empty());
        when(cortex.isStarted()).thenReturn(false);
        String unparsable = rules("groups:\n  - name: bad\n    rules:\n      - record: bad name\n        expr: up\n");
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        service.createRuleGroupsNamespace(REGION, workspaceId, "broken", unparsable, null);
        verify(cortex, never()).putRuleGroup(anyString(), anyString(), anyString(), anyString());

        cortexStarted(2);
        when(cortex.putRuleGroup(CORTEX, tenant, "broken", groupYaml(unparsable, 0)))
                .thenReturn("invalid recording rule name: bad name");
        assertEquals(CORTEX, service.syncedCortex());
        assertEquals(CORTEX, service.syncedCortex());

        verify(cortex, times(2)).putRuleGroup(eq(CORTEX), eq(tenant), eq("records"), anyString());
        RuleGroupsNamespace broken = service.describeRuleGroupsNamespace(REGION, workspaceId, "broken");
        assertEquals("CREATION_FAILED", broken.getStatus());
        assertEquals("invalid recording rule name: bad name", broken.getStatusReason());
        assertEquals("ACTIVE", service.describeRuleGroupsNamespace(REGION, workspaceId, "records").getStatus());
        verify(cortex).writeRuntimeConfig(CortexRuntimeConfig.EMPTY);
    }

    @Test
    void aReplacedCortexIsHandedEverythingAgainOnItsFirstUse() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        service.syncedCortex();
        verify(cortex, times(2)).putRuleGroup(eq(CORTEX), eq(tenant), eq("records"), anyString());

        cortexStarted(2);
        assertEquals(CORTEX, service.syncedCortex());

        verify(cortex, times(4)).putRuleGroup(eq(CORTEX), eq(tenant), eq("records"), anyString());
    }

    @Test
    void aPutCortexFailsPartWayPutsBackTheGroupsItReplaced() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        String changed = rules("""
                groups:
                  - name: first
                    rules: []
                  - name: third
                    rules: []
                """);
        when(cortex.putRuleGroup(CORTEX, tenant, "records", groupYaml(changed, 1)))
                .thenThrow(new AwsException("InternalServerException", "Cortex answered 500", 500));

        AwsException e = assertThrows(AwsException.class,
                () -> service.putRuleGroupsNamespace(REGION, workspaceId, "records", changed));

        assertEquals("InternalServerException", e.getErrorCode());
        // "first" goes back to the stored version, so Cortex runs the file stored and no mix of the two.
        verify(cortex, times(2)).putRuleGroup(CORTEX, tenant, "records", groupYaml(TWO_GROUPS, 0));
        assertEquals(TWO_GROUPS, service.describeRuleGroupsNamespace(REGION, workspaceId, "records").getEncodedData());
    }

    @Test
    void aNewGroupCortexDidNotAnswerForIsDeletedWhenThePutIsUndone() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        String changed = rules("""
                groups:
                  - name: first
                    rules: []
                  - name: third
                    rules: []
                """);
        // A timeout: Cortex may have stored the group without answering.
        when(cortex.putRuleGroup(CORTEX, tenant, "records", groupYaml(changed, 1)))
                .thenThrow(new AwsException("InternalServerException", "Cortex did not answer", 500));

        assertThrows(AwsException.class,
                () -> service.putRuleGroupsNamespace(REGION, workspaceId, "records", changed));

        verify(cortex).deleteRuleGroup(CORTEX, tenant, "records", "third");
    }

    @Test
    void whatCortexKeepsOfAFailedCreateIsDeletedOnItsNextUse() {
        AwsException failed = new AwsException("InternalServerException", "Cortex did not answer", 500);
        when(cortex.putRuleGroup(CORTEX, tenant, "records", groupYaml(TWO_GROUPS, 1))).thenThrow(failed);
        doThrow(failed).when(cortex).deleteRuleGroup(CORTEX, tenant, "records", "first");

        assertThrows(AwsException.class,
                () -> service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null));
        verify(cortex, never()).deleteNamespace(anyString(), anyString(), anyString());

        assertEquals(CORTEX, service.syncedCortex());
        service.syncedCortex();

        // Stored nowhere, so the group Cortex kept goes, once.
        verify(cortex).deleteNamespace(CORTEX, tenant, "records");
        assertThrows(AwsException.class, () -> service.describeRuleGroupsNamespace(REGION, workspaceId, "records"));
    }

    @Test
    void aCortexStillHoldingPartOfARefusedNamespaceServesNoRequestUntilItIsSettled() {
        // Stored unchecked while no Cortex could start.
        doReturn(Optional.empty()).when(cortex).ready();
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        when(cortex.putRuleGroup(CORTEX, tenant, "records", groupYaml(TWO_GROUPS, 1))).thenReturn("refused");
        doThrow(new AwsException("InternalServerException", "Cortex did not answer", 500))
                .when(cortex).deleteRuleGroup(CORTEX, tenant, "records", "first");

        AwsException e = assertThrows(AwsException.class, service::syncedCortex);

        assertEquals("InternalServerException", e.getErrorCode());
        assertEquals("CREATION_FAILED",
                service.describeRuleGroupsNamespace(REGION, workspaceId, "records").getStatus());
        // Once Cortex deletes the group it took, it serves.
        doNothing().when(cortex).deleteRuleGroup(CORTEX, tenant, "records", "first");
        assertEquals(CORTEX, service.syncedCortex());
    }

    @Test
    void anUpdateCortexRefusesWhenHandedOverLeavesNothingOfTheNamespaceOrDefinitionRunning() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        service.createAlertManagerDefinition(REGION, workspaceId, DEFINITION);
        // Updates stored unchecked while the Cortex holding the first versions could not be reached.
        doReturn(Optional.empty()).when(cortex).ready();
        String changed = rules("""
                groups:
                  - name: first
                    rules:
                      - record: job:up:max
                        expr: max by (job) (up)
                  - name: second
                    rules: []
                """);
        service.putRuleGroupsNamespace(REGION, workspaceId, "records", changed);
        service.putAlertManagerDefinition(REGION, workspaceId, DEFINITION);
        when(cortex.putRuleGroup(CORTEX, tenant, "records", groupYaml(changed, 1))).thenReturn("refused");
        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString())).thenReturn("refused");

        assertEquals(CORTEX, service.syncedCortex());

        // Neither the old "second" beside the new "first" nor the old definition runs while reported failed.
        verify(cortex).deleteNamespace(CORTEX, tenant, "records");
        verify(cortex).deleteAlertManagerDefinition(CORTEX, tenant);
        assertEquals("refused", service.describeRuleGroupsNamespace(REGION, workspaceId, "records").getStatusReason());
        assertEquals("refused", service.describeAlertManagerDefinition(REGION, workspaceId).getStatusReason());
    }

    @Test
    void aWorkspaceMayNotHoldMoreRulesThanItsQuota() {
        StringBuilder many = new StringBuilder("groups:\n  - name: many\n    rules:\n");
        IntStream.range(0, 1999).forEach(i -> many.append("      - record: r").append(i).append("\n        expr: up\n"));
        service.createRuleGroupsNamespace(REGION, workspaceId, "many", rules(many.toString()), null);

        AwsException e = assertThrows(AwsException.class,
                () -> service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null));

        assertEquals("ServiceQuotaExceededException", e.getErrorCode());
        assertEquals(402, e.getHttpStatus());
        assertEquals("L-3D15CDB4", e.getExtendedData().get("quotaCode"));
        assertEquals("aps", e.getExtendedData().get("serviceCode"));
        // Replacing the namespace that holds them is counted without its old rules.
        service.putRuleGroupsNamespace(REGION, workspaceId, "many", TWO_GROUPS);
    }

    // Catches: a rule group evaluated more often than AMP's minimum interval accepted by a create or a put, or refused
    // as anything but the adjustable quota with its code; a group at the minimum, with no interval or with 0 refused.
    @Test
    void aRuleGroupEvaluatedMoreOftenThanTheQuotaAllowsIsRefused() {
        AwsException created = assertThrows(AwsException.class, () -> service.createRuleGroupsNamespace(REGION,
                workspaceId, "fast", evaluatedEvery("fast", "15s"), null));
        service.createRuleGroupsNamespace(REGION, workspaceId, "steady", evaluatedEvery("steady", "30s"), null);
        AwsException put = assertThrows(AwsException.class, () -> service.putRuleGroupsNamespace(REGION, workspaceId,
                "steady", evaluatedEvery("steady", "500ms")));
        service.putRuleGroupsNamespace(REGION, workspaceId, "steady", evaluatedEvery("steady", "0s"));
        service.putRuleGroupsNamespace(REGION, workspaceId, "steady", TWO_GROUPS);

        assertEquals("ServiceQuotaExceededException", created.getErrorCode());
        assertEquals(402, created.getHttpStatus());
        assertEquals("Rule evaluation interval is 30 seconds: the rule group fast is evaluated every 15000 "
                + "milliseconds.", created.getMessage());
        assertEquals(Map.of("resourceId", workspaceId, "resourceType", "Workspace", "serviceCode", "aps",
                "quotaCode", "L-8DEDEE8E"), created.getExtendedData());
        assertEquals("L-8DEDEE8E", put.getExtendedData().get("quotaCode"));
        assertTrue(put.getMessage().endsWith("the rule group steady is evaluated every 500 milliseconds."),
                put.getMessage());
    }

    // Catches: a definition with more inhibition rules or routing tree nodes than AMP's quotas accepted by a create or
    // a put, or refused as anything but those adjustable quotas with their codes; one at both quotas refused.
    @Test
    void anAlertManagerDefinitionPastItsQuotasIsRefused() {
        AwsException inhibitions = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, definition(101, 1)));
        AwsException routes = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, definition(0, 101)));
        service.createAlertManagerDefinition(REGION, workspaceId, definition(100, 100));
        AwsException put = assertThrows(AwsException.class,
                () -> service.putAlertManagerDefinition(REGION, workspaceId, definition(0, 101)));

        assertEquals("ServiceQuotaExceededException", inhibitions.getErrorCode());
        assertEquals(402, inhibitions.getHttpStatus());
        assertEquals("Inhibition rules in alert manager definition file is 100: 101 exceeds it.",
                inhibitions.getMessage());
        assertEquals("L-46D5E194", inhibitions.getExtendedData().get("quotaCode"));
        assertEquals("Nodes in alert manager routing tree is 100: 101 exceeds it.", routes.getMessage());
        assertEquals("L-E3E60B3E", routes.getExtendedData().get("quotaCode"));
        assertEquals("L-E3E60B3E", put.getExtendedData().get("quotaCode"));
    }

    @Test
    void anAlertManagerDefinitionPublishesToFlociAndDescribesAsSent() {
        AlertManagerDefinition created = service.createAlertManagerDefinition(REGION, workspaceId, DEFINITION);

        assertEquals("ACTIVE", created.getStatus());
        verify(cortex).putAlertManagerDefinition(eq(CORTEX), eq(tenant), contains("api_url: " + FLOCI));
        assertEquals(DEFINITION, service.describeAlertManagerDefinition(REGION, workspaceId).getEncodedData());
        AwsException again = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, DEFINITION));
        assertEquals("ConflictException", again.getErrorCode());
    }

    @Test
    void aWorkspaceKeepsItsKeyAcrossARestartSoACortexSetByItsUrlKeepsSigningWithIt() {
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        StorageFactory shared = mock(StorageFactory.class);
        when(shared.create(anyString(), anyString(), any())).thenAnswer(invocation -> stores.computeIfAbsent(
                invocation.getArgument(1), file -> AccountAwareStorageBackend.inMemory(ACCOUNT)));
        ApsService before = restartable(shared, new ApsAlertManagerKeys(shared));
        String workspace = before.createWorkspace(REGION, "restarted", null, null).getWorkspaceId();
        before.createAlertManagerDefinition(REGION, workspace, DEFINITION);

        ServicePrincipalKeys restarted = new ApsAlertManagerKeys(shared);
        String arn = restartable(shared, restarted).describeWorkspace(REGION, workspace).getArn();

        // Kept in AMP's storage, under its storage mode, as the workspaces are.
        verify(shared, times(2)).create(eq("aps"), eq("aps-alert-manager-keys.json"), any());
        // The key the definition was handed with is the one the Floci that starts finds for the workspace.
        verify(cortex).putAlertManagerDefinition(eq(CORTEX), eq(ACCOUNT + "_" + workspace),
                contains("access_key: " + restarted.issue("aps", arn, ACCOUNT).accessKeyId()));
    }

    private ApsService restartable(StorageFactory storageFactory, ServicePrincipalKeys keys) {
        return new ApsService(storageFactory, new RegionResolver(REGION, ACCOUNT),
                new ApsEndpointFormatter(false, null, "http://localhost:4566"), mock(TlsCertificateManager.class),
                cortex, () -> FLOCI, new ApsLoggingStore(storageFactory), (name, groupRegion) -> false,
                new ApsScraperStore(storageFactory), new ApsAnomalyDetectorStore(storageFactory), keys);
    }

    @Test
    void aDefinitionCortexRefusesIsNotKept() {
        when(cortex.putAlertManagerDefinition(eq(CORTEX), eq(tenant), anyString()))
                .thenReturn("error validating Alertmanager config: undefined receiver \"nope\" used in route");

        AwsException e = assertThrows(AwsException.class,
                () -> service.createAlertManagerDefinition(REGION, workspaceId, DEFINITION));

        assertEquals("ValidationException", e.getErrorCode());
        assertTrue(e.getMessage().contains("undefined receiver"), e.getMessage());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeAlertManagerDefinition(REGION, workspaceId)).getErrorCode());
    }

    @Test
    void aDefinitionIsReplacedOnlyOnceCreatedAndDeletedFromCortex() {
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.putAlertManagerDefinition(REGION, workspaceId, DEFINITION)).getErrorCode());
        service.createAlertManagerDefinition(REGION, workspaceId, DEFINITION);

        AlertManagerDefinition replaced = service.putAlertManagerDefinition(REGION, workspaceId, DEFINITION);
        service.deleteAlertManagerDefinition(REGION, workspaceId);

        assertEquals("ACTIVE", replaced.getStatus());
        verify(cortex).deleteAlertManagerDefinition(CORTEX, tenant);
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.deleteAlertManagerDefinition(REGION, workspaceId)).getErrorCode());
    }

    @Test
    void aWorkspaceConfigurationHasAmpsDefaultsUntilSet() {
        WorkspaceConfiguration configuration = service.describeWorkspaceConfiguration(REGION, workspaceId);

        assertEquals(150, configuration.getRetentionPeriodInDays());
        assertEquals(60, configuration.getOutOfOrderTimeWindowInSeconds());
        assertEquals(60, configuration.getRuleQueryOffsetInSeconds());
        assertEquals(List.of(), configuration.getLimitsPerLabelSet());
    }

    @Test
    void anUpdateSetsTheMembersGivenAndCortexAppliesThemToTheTenant() {
        service.updateWorkspaceConfiguration(REGION, workspaceId, null, 30, null, null);
        service.updateWorkspaceConfiguration(REGION, workspaceId,
                List.of(new LabelSetLimit(Map.of("team", "a"), 5L)), null, 600, 0);

        WorkspaceConfiguration configuration = service.describeWorkspaceConfiguration(REGION, workspaceId);
        assertEquals(30, configuration.getRetentionPeriodInDays());
        assertEquals(600, configuration.getOutOfOrderTimeWindowInSeconds());
        assertEquals(0, configuration.getRuleQueryOffsetInSeconds());
        assertEquals(Map.of("team", "a"), configuration.getLimitsPerLabelSet().get(0).getLabelSet());
        ArgumentCaptor<String> files = ArgumentCaptor.forClass(String.class);
        verify(cortex, times(3)).writeRuntimeConfig(files.capture());
        String last = files.getAllValues().get(files.getAllValues().size() - 1);
        assertTrue(last.contains(tenant + ":"), last);
        assertTrue(last.contains("compactor_blocks_retention_period: 720h"), last);
        assertTrue(last.contains("out_of_order_time_window: 600s"), last);
    }

    @Test
    void aConfigurationOutsideAmpsBoundsIsRefused() {
        assertEquals("ValidationException", refusal(null, null, null, null).getErrorCode());
        assertEquals("ValidationException", refusal(null, 1096, null, null).getErrorCode());
        assertEquals("ValidationException", refusal(null, 0, null, null).getErrorCode());
        assertEquals("ValidationException", refusal(null, null, null, 86_401).getErrorCode());
        assertEquals("ValidationException", refusal(null, null, -1, null).getErrorCode());
        AwsException window = refusal(null, null, 601, null);
        assertEquals("ServiceQuotaExceededException", window.getErrorCode());
        assertEquals("L-719BEE64", window.getExtendedData().get("quotaCode"));
        List<LabelSetLimit> tooMany = new ArrayList<>();
        IntStream.range(0, 101).forEach(i -> tooMany.add(new LabelSetLimit(Map.of("team", "t" + i), 1L)));
        assertEquals("L-2C2449DB", refusal(tooMany, null, null, null).getExtendedData().get("quotaCode"));
    }

    @Test
    void labelSetsAreCheckedAsTheModelDocumentsThem() {
        for (Map<String, String> labelSet : List.of(Map.of("1team", "a"), Map.of("team", " "),
                Map.of("team", "caf\u00e9"), Map.of("team", "a\tb"), Map.of("__name__", "9metric"))) {
            assertEquals("ValidationException",
                    refusal(List.of(new LabelSetLimit(labelSet, 1L)), null, null, null).getErrorCode(),
                    labelSet::toString);
        }
        assertEquals("ValidationException", refusal(List.of(new LabelSetLimit(Map.of("team", "a"), -1L)), null,
                null, null).getErrorCode());
        AwsException twice = refusal(List.of(new LabelSetLimit(Map.of("team", "a"), 1L),
                new LabelSetLimit(Map.of("team", "a"), 2L)), null, null, null);
        assertTrue(twice.getMessage().contains("unique"), twice.getMessage());
        service.updateWorkspaceConfiguration(REGION, workspaceId, List.of(
                new LabelSetLimit(Map.of("__name__", "http_requests:total"), 1L), new LabelSetLimit(Map.of(), 0L)),
                null, null, null);
    }

    @Test
    void deletingAWorkspaceDeletesItsTenantFromARunningCortex() {
        service.updateWorkspaceConfiguration(REGION, workspaceId, null, 30, null, null);

        service.deleteWorkspace(REGION, workspaceId);

        verify(cortex).deleteTenant(CORTEX, tenant);
        verify(cortex).writeRuntimeConfig(CortexRuntimeConfig.EMPTY);
    }

    @Test
    void aConfigurationCortexCannotBeGivenIsNotKept() {
        service.updateWorkspaceConfiguration(REGION, workspaceId, null, 30, null, null);
        when(cortex.writeRuntimeConfig(anyString())).thenThrow(new IllegalStateException("copy failed"));

        AwsException e = assertThrows(AwsException.class,
                () -> service.updateWorkspaceConfiguration(REGION, workspaceId, null, 60, 120, null));

        assertEquals("InternalServerException", e.getErrorCode());
        WorkspaceConfiguration kept = service.describeWorkspaceConfiguration(REGION, workspaceId);
        assertEquals(30, kept.getRetentionPeriodInDays());
        assertEquals(60, kept.getOutOfOrderTimeWindowInSeconds());
        // The next use of Cortex gives it the stored configuration again.
        doReturn(true).when(cortex).writeRuntimeConfig(anyString());
        service.syncedCortex();
        ArgumentCaptor<String> files = ArgumentCaptor.forClass(String.class);
        verify(cortex, times(4)).writeRuntimeConfig(files.capture());
        assertTrue(files.getValue().contains("compactor_blocks_retention_period: 720h"), files.getValue());
    }

    @Test
    void aWorkspaceIsDeletedWhatCortexFailsToDeleteOfItsTenantIsDeletedOnItsNextUse() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        service.createAlertManagerDefinition(REGION, workspaceId, DEFINITION);
        when(cortex.deleteTenant(CORTEX, tenant)).thenReturn(false);
        when(cortex.writeRuntimeConfig(anyString())).thenThrow(new IllegalStateException("copy failed"));

        service.deleteWorkspace(REGION, workspaceId);

        assertThrows(AwsException.class, () -> service.describeWorkspace(REGION, workspaceId));
        doReturn(true).when(cortex).writeRuntimeConfig(anyString());
        service.syncedCortex();
        verify(cortex).deleteNamespace(CORTEX, tenant, "records");
        verify(cortex).deleteAlertManagerDefinition(CORTEX, tenant);
    }

    @Test
    void aNamespaceAndDefinitionDeletedWhileCortexCannotBeReachedAreDeletedFromItOnItsNextUse() {
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        service.createAlertManagerDefinition(REGION, workspaceId, DEFINITION);
        // A started Cortex that stays unhealthy past its health wait.
        doReturn(Optional.empty()).when(cortex).ready();

        service.deleteRuleGroupsNamespace(REGION, workspaceId, "records");
        service.deleteAlertManagerDefinition(REGION, workspaceId);

        verify(cortex, never()).deleteNamespace(anyString(), anyString(), anyString());
        verify(cortex, never()).deleteAlertManagerDefinition(anyString(), anyString());
        service.syncedCortex();
        verify(cortex).deleteNamespace(CORTEX, tenant, "records");
        verify(cortex).deleteAlertManagerDefinition(CORTEX, tenant);
    }

    @Test
    void deletingAWorkspaceStartsNoCortex() {
        when(cortex.isStarted()).thenReturn(false);

        service.deleteWorkspace(REGION, workspaceId);

        verify(cortex, never()).ready();
        verify(cortex, never()).deleteTenant(anyString(), anyString());
    }

    @Test
    void aWorkspaceDeletedWhileNoCortexRunsIsDeletedWholeByTheNextCortexThatKeepsData() {
        when(cortex.keepsData()).thenReturn(true);
        when(cortex.isStarted()).thenReturn(false);

        service.deleteWorkspace(REGION, workspaceId);

        verify(cortex, never()).ready();
        // The next Cortex starts on what the last one held, this tenant's samples included.
        cortexStarted(2);
        service.syncedCortex();
        verify(cortex).deleteTenant(CORTEX, tenant);
        cortexStarted(3);
        service.syncedCortex();
        verify(cortex).deleteTenant(CORTEX, tenant);
    }

    @Test
    void aCortexThatKeepsDataIsMadeToDeleteWhatIsStoredNowhere() {
        when(cortex.keepsData()).thenReturn(true);
        service.createRuleGroupsNamespace(REGION, workspaceId, "records", TWO_GROUPS, null);
        String other = service.createWorkspace(REGION, "defined", null, null).getWorkspaceId();
        String otherTenant = ACCOUNT + "_" + other;
        service.createAlertManagerDefinition(REGION, other, DEFINITION);
        String gone = ACCOUNT + "_ws-deleted-before-a-restart";
        String goneDefinition = ACCOUNT + "_ws-deleted-with-only-a-definition";
        when(cortex.ruleNamespaces(CORTEX)).thenReturn(Map.of(
                tenant, Set.of("records", "deleted"),
                gone, Set.of("records")));
        when(cortex.alertManagerTenants(CORTEX)).thenReturn(Set.of(tenant, otherTenant, goneDefinition));

        cortexStarted(2);
        service.syncedCortex();

        verify(cortex).deleteNamespace(CORTEX, tenant, "deleted");
        verify(cortex, never()).deleteNamespace(CORTEX, tenant, "records");
        verify(cortex).deleteAlertManagerDefinition(CORTEX, tenant);
        verify(cortex, never()).deleteAlertManagerDefinition(CORTEX, otherTenant);
        verify(cortex).deleteTenant(CORTEX, gone);
        verify(cortex).deleteTenant(CORTEX, goneDefinition);
        verify(cortex, never()).deleteTenant(CORTEX, tenant);
        verify(cortex, never()).deleteTenant(CORTEX, otherTenant);
        verify(cortex, never()).deleteNamespace(CORTEX, gone, "records");
    }

    @Test
    void aWorkspaceWhoseCreateIsKeptForItsTokenIsDeletedWholeAsAny() {
        when(cortex.keepsData()).thenReturn(true);
        when(cortex.isStarted()).thenReturn(false);
        String tokened = service.createWorkspace(REGION, "tokened", null, null, "create-once").getWorkspaceId();

        service.deleteWorkspace(REGION, tokened);
        cortexStarted(2);
        service.syncedCortex();

        verify(cortex).deleteTenant(CORTEX, ACCOUNT + "_" + tokened);
    }

    @Test
    void aTenantLeftToDeleteDoesNotHoldUpACortexThatNeverHeldIt() {
        when(cortex.keepsData()).thenReturn(true);
        when(cortex.isStarted()).thenReturn(false);
        service.deleteWorkspace(REGION, workspaceId);

        // Floci restarted on a Cortex given by URL, with AMP's records kept.
        when(cortex.keepsData()).thenReturn(false);
        cortexStarted(2);

        assertEquals(CORTEX, service.syncedCortex());
        verify(cortex, never()).deleteTenant(anyString(), anyString());
    }

    @Test
    void aCortexThatKeepsNoDataIsNotAskedWhatItHolds() {
        cortexStarted(2);
        service.syncedCortex();

        verify(cortex, never()).ruleNamespaces(anyString());
        verify(cortex, never()).alertManagerTenants(anyString());
    }

    @Test
    void aTenantCortexDeletesWithItsWorkspaceIsNotDeletedAgainByTheNextCortex() {
        when(cortex.keepsData()).thenReturn(true);
        service.syncedCortex();

        service.deleteWorkspace(REGION, workspaceId);

        verify(cortex).deleteTenant(CORTEX, tenant);
        cortexStarted(2);
        service.syncedCortex();
        verify(cortex, times(1)).deleteTenant(CORTEX, tenant);
    }

    @Test
    void aTenantHoldingOnlySamplesCortexFailsToDeleteHoldsUpNothingAndIsDeletedByTheNextCortex() {
        when(cortex.keepsData()).thenReturn(true);
        service.syncedCortex();
        when(cortex.deleteTenant(CORTEX, tenant)).thenReturn(false);

        service.deleteWorkspace(REGION, workspaceId);

        // Its alert manager is deleted one by one; its samples, which no workspace reaches, wait for the next Cortex.
        assertEquals(CORTEX, service.syncedCortex());
        verify(cortex).deleteAlertManagerDefinition(CORTEX, tenant);
        verify(cortex, times(2)).deleteTenant(CORTEX, tenant);
        service.syncedCortex();
        verify(cortex, times(2)).deleteTenant(CORTEX, tenant);
        cortexStarted(2);
        service.syncedCortex();
        verify(cortex, times(3)).deleteTenant(CORTEX, tenant);
        cortexStarted(3);
        service.syncedCortex();
        verify(cortex, times(3)).deleteTenant(CORTEX, tenant);
    }

    @Test
    void aDeletedWorkspacesRulesAndAlertsCortexFailsToDeleteHoldUpCortexUntilDeletedOneByOne() {
        when(cortex.keepsData()).thenReturn(true);
        String gone = ACCOUNT + "_ws-deleted-before-a-restart";
        when(cortex.ruleNamespaces(CORTEX)).thenReturn(Map.of(gone, Set.of("records")));
        when(cortex.alertManagerTenants(CORTEX)).thenReturn(Set.of(gone));
        cortexStarted(2);
        when(cortex.deleteTenant(CORTEX, gone)).thenReturn(false);

        // Cortex would go on evaluating its rules and sending its alerts, so the data plane waits, as for any change
        // unsettled.
        AwsException e = assertThrows(AwsException.class, service::syncedCortex);
        assertEquals("InternalServerException", e.getErrorCode());
        when(cortex.ruleNamespaces(CORTEX)).thenReturn(Map.of());
        when(cortex.alertManagerTenants(CORTEX)).thenReturn(Set.of());
        assertEquals(CORTEX, service.syncedCortex());
        verify(cortex).deleteNamespace(CORTEX, gone, "records");
        verify(cortex).deleteAlertManagerDefinition(CORTEX, gone);
        verify(cortex, times(2)).deleteTenant(CORTEX, gone);
    }

    /** The refusal of the update, which leaves the configuration as it was. */
    private AwsException refusal(List<LabelSetLimit> labelSets, Integer retention, Integer window, Integer offset) {
        WorkspaceConfiguration before = service.describeWorkspaceConfiguration(REGION, workspaceId);
        AwsException e = assertThrows(AwsException.class,
                () -> service.updateWorkspaceConfiguration(REGION, workspaceId, labelSets, retention, window, offset));
        WorkspaceConfiguration after = service.describeWorkspaceConfiguration(REGION, workspaceId);
        assertEquals(before.getRetentionPeriodInDays(), after.getRetentionPeriodInDays());
        assertEquals(before.getOutOfOrderTimeWindowInSeconds(), after.getOutOfOrderTimeWindowInSeconds());
        assertEquals(before.getLimitsPerLabelSet().size(), after.getLimitsPerLabelSet().size());
        return e;
    }

    private static String groupYaml(String encodedRules, int index) {
        return ApsRulesFile.parse(Base64.getDecoder().decode(encodedRules)).groups().get(index).yaml();
    }

    private static String rules(String rules) {
        return encoded(rules);
    }

    /** A namespace of one rule group, {@code name}, evaluated every {@code interval}. */
    private static String evaluatedEvery(String name, String interval) {
        return rules("groups:\n  - name: " + name + "\n    interval: " + interval + "\n    rules:\n"
                + "      - record: r\n        expr: up\n");
    }

    /**
     * A definition of {@code inhibitions} inhibition rules and a routing tree of {@code routes} nodes: the top route
     * and the routes under it.
     */
    private static String definition(int inhibitions, int routes) {
        StringBuilder config = new StringBuilder("route:\n  receiver: default\n");
        if (routes > 1) {
            config.append("  routes:\n");
            for (int node = 1; node < routes; node++) {
                config.append("    - receiver: default\n");
            }
        }
        config.append("receivers:\n  - name: default\n    sns_configs:\n")
                .append("      - topic_arn: arn:aws:sns:us-east-1:000000000000:alerts\n")
                .append("        sigv4:\n          region: us-east-1\n");
        if (inhibitions > 0) {
            config.append("inhibit_rules:\n");
            for (int rule = 0; rule < inhibitions; rule++) {
                config.append("  - source_matchers: ['a=\"").append(rule).append("\"']\n")
                        .append("    target_matchers: ['b=\"").append(rule).append("\"']\n");
            }
        }
        return encoded("alertmanager_config: |\n" + config.toString().indent(2));
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
