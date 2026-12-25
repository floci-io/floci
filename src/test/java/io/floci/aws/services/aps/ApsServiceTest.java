package io.floci.aws.services.aps;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.RuleGroupsNamespace;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsServiceTest {

    private static final String US_EAST_1 = "us-east-1";
    private static final String EU_WEST_1 = "eu-west-1";
    private static final String RULES = Base64.getEncoder().encodeToString(
            "groups:\n- name: alerts\n  rules: []\n".getBytes(StandardCharsets.UTF_8));

    private final TlsCertificateManager certificates = Mockito.mock(TlsCertificateManager.class);
    /** No Cortex starts: what is written is stored, as without Docker. */
    private final CortexAdminClient cortex = Mockito.mock(CortexAdminClient.class);
    private StorageFactory storageFactory;
    private ApsService service;
    private final Map<String, StorageBackend<String, ?>> backendsByFile = new HashMap<>();

    @BeforeEach
    void setUp() {
        backendsByFile.clear();
        storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> {
                    StorageBackend<String, ?> backend = AccountAwareStorageBackend.inMemory("000000000000");
                    backendsByFile.put(invocation.getArgument(1), backend);
                    return backend;
                });

        service = new ApsService(storageFactory, new RegionResolver(US_EAST_1, "000000000000"),
                new ApsEndpointFormatter(false, null, "http://localhost:4566"), certificates, cortex,
                () -> "http://floci.test:4566");
    }

    // Catches: an account's workspace past AMP's quota per Region made, or refused as anything but the adjustable quota
    // with its code; a workspace of another Region, a retried create, or a create after a delete refused at the limit.
    @Test
    void anAccountsWorkspacesInARegionStopAtTheQuota() {
        long most = ApsQuotas.table().value(CortexLimits.WORKSPACES);
        String first = service.createWorkspace(US_EAST_1, "first", null, null, "token-0").getWorkspaceId();
        for (long made = 1; made < most; made++) {
            service.createWorkspace(US_EAST_1, "more", null, null);
        }

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createWorkspace(US_EAST_1, "past", null, null));

        assertEquals("ServiceQuotaExceededException", refused.getErrorCode());
        assertEquals(402, refused.getHttpStatus());
        assertEquals("Workspaces per region per account is 25: 26 exceeds it.", refused.getMessage());
        assertEquals(Map.of("serviceCode", "aps", "quotaCode", "L-8873DB23"), refused.getExtendedData());
        assertEquals(most, service.listWorkspaces(US_EAST_1, null, null, null).items().size());
        assertEquals(first, service.createWorkspace(US_EAST_1, "first", null, null, "token-0").getWorkspaceId());
        service.createWorkspace(EU_WEST_1, "elsewhere", null, null);
        service.deleteWorkspace(US_EAST_1, first);
        service.createWorkspace(US_EAST_1, "again", null, null);
    }

    @Test
    void createWorkspaceIsActiveWithArnAndEndpoint() {
        PrometheusWorkspace workspace =
                service.createWorkspace(US_EAST_1, "my-workspace", Map.of("team", "devops"), null);

        assertTrue(workspace.getWorkspaceId().startsWith("ws-"));
        assertEquals("ACTIVE", workspace.getStatus());
        assertEquals("arn:aws:aps:us-east-1:000000000000:workspace/" + workspace.getWorkspaceId(),
                workspace.getArn());
        assertEquals("http://aps-workspaces.us-east-1.localhost.floci.io:4566/workspaces/"
                + workspace.getWorkspaceId() + "/", workspace.getPrometheusEndpoint());
        assertNotNull(workspace.getCreatedAt());
        assertEquals("devops", workspace.getTags().get("team"));
    }

    @Test
    void theCertificateNamesTheEndpointHostOfEachRegionAWorkspaceIsCreatedIn() {
        service.createWorkspace(US_EAST_1, null, null, null);
        service.createWorkspace(EU_WEST_1, null, null, null);

        verify(certificates).ensureHost("aps-workspaces.us-east-1.localhost.floci.io");
        verify(certificates).ensureHost("aps-workspaces.eu-west-1.localhost.floci.io");
    }

    @Test
    void awsFormEndpointsLeaveTheCertificateToDnsSpoofing() {
        ApsService awsForm = new ApsService(storageFactory, new RegionResolver(US_EAST_1, "000000000000"),
                new ApsEndpointFormatter(true, null, "http://localhost:4566"), certificates, cortex,
                () -> "http://floci.test:4566");

        PrometheusWorkspace workspace = awsForm.createWorkspace(US_EAST_1, null, null, null);

        assertEquals("https://aps-workspaces.us-east-1.amazonaws.com/workspaces/" + workspace.getWorkspaceId() + "/",
                workspace.getPrometheusEndpoint());
        verify(certificates, never()).ensureHost(Mockito.anyString());
    }

    @Test
    void describeWorkspaceUnknownIdThrowsResourceNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.describeWorkspace(US_EAST_1, "ws-missing"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    // Catches: a Prometheus-compatible request naming another account's workspace by its id answered as not found,
    // which no policy of the owner could then grant, one the caller may not share it for reaching it, the caller's own
    // workspace no longer reached, another Region's workspace reached, or DescribeWorkspace reaching it too.
    @Test
    void aPrometheusCompatibleRequestReachesTheWorkspaceOfItsIdInWhicheverAccountHoldsIt() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "shared", null, null);
        @SuppressWarnings("unchecked")
        StorageBackend<String, PrometheusWorkspace> workspaces =
                (StorageBackend<String, PrometheusWorkspace>) backendsByFile.get("aps-workspaces.json");
        String key = workspaces.keys().stream().filter(stored -> stored.endsWith(workspace.getWorkspaceId()))
                .findFirst().orElseThrow();
        AccountAwareStorageBackend.putInAccount(workspaces, "111122223333", key, workspace);
        workspaces.delete(key);

        assertEquals(workspace.getArn(), service.reachedWorkspace(US_EAST_1, workspace.getWorkspaceId(),
                held -> true).getArn());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.reachedWorkspace(US_EAST_1, workspace.getWorkspaceId(), held -> false)).getErrorCode());
        assertEquals(workspace.getArn(), service.heldInAnyAccount(US_EAST_1, workspace.getWorkspaceId())
                .orElseThrow().getArn());
        assertThrows(AwsException.class, () -> service.describeWorkspace(US_EAST_1, workspace.getWorkspaceId()));
        AwsException elsewhere = assertThrows(AwsException.class,
                () -> service.reachedWorkspace(EU_WEST_1, workspace.getWorkspaceId(), held -> true));
        assertEquals("ResourceNotFoundException", elsewhere.getErrorCode());
        assertEquals(404, elsewhere.getHttpStatus());
        assertTrue(service.heldInAnyAccount(US_EAST_1, "ws-missing").isEmpty());

        PrometheusWorkspace own = service.createWorkspace(US_EAST_1, "own", null, null);
        assertEquals(own.getArn(), service.reachedWorkspace(US_EAST_1, own.getWorkspaceId(), held -> false).getArn());
    }

    // Catches: the tags of another account's workspace, which a Prometheus-compatible request reaches and IAM decides
    // on, read as none, so a tag condition on it is skipped; or another account's namespace, which none reaches, read.
    @Test
    void storedTagsReadAnotherAccountsWorkspaceButNotItsNamespace() {
        String owner = "111122223333";
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "shared", Map.of("team", "metrics"), null);
        RuleGroupsNamespace namespace = service.createRuleGroupsNamespace(US_EAST_1, workspace.getWorkspaceId(),
                "alerts", RULES, Map.of("team", "metrics"));
        for (String file : List.of("aps-workspaces.json", "aps-rule-groups-namespaces.json")) {
            @SuppressWarnings("unchecked")
            StorageBackend<String, Object> stored = (StorageBackend<String, Object>) backendsByFile.get(file);
            for (String key : stored.keys()) {
                Object value = stored.get(key).orElseThrow();
                if (value instanceof PrometheusWorkspace held) {
                    held.setArn(held.getArn().replace(":000000000000:", ":" + owner + ":"));
                } else if (value instanceof RuleGroupsNamespace held) {
                    held.setArn(held.getArn().replace(":000000000000:", ":" + owner + ":"));
                }
                AccountAwareStorageBackend.putInAccount(stored, owner, key, value);
                stored.delete(key);
            }
        }

        assertEquals(Map.of("team", "metrics"),
                service.storedTags(workspace.getArn().replace(":000000000000:", ":" + owner + ":")));
        assertEquals(Map.of(), service.storedTags(namespace.getArn().replace(":000000000000:", ":" + owner + ":")));
    }

    @Test
    void describeWorkspaceAfterDeleteThrowsResourceNotFound() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "doomed", null, null);
        service.deleteWorkspace(US_EAST_1, workspace.getWorkspaceId());

        AwsException ex = assertThrows(AwsException.class,
                () -> service.describeWorkspace(US_EAST_1, workspace.getWorkspaceId()));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void workspacesAreScopedToTheirRegion() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "regional", null, null);

        AwsException describe = assertThrows(AwsException.class,
                () -> service.describeWorkspace(EU_WEST_1, workspace.getWorkspaceId()));
        assertEquals("ResourceNotFoundException", describe.getErrorCode());

        assertEquals(0, service.listWorkspaces(EU_WEST_1, null, null, null).items().size());
        assertEquals(1, service.listWorkspaces(US_EAST_1, null, null, null).items().size());

        AwsException delete = assertThrows(AwsException.class,
                () -> service.deleteWorkspace(EU_WEST_1, workspace.getWorkspaceId()));
        assertEquals("ResourceNotFoundException", delete.getErrorCode());
        // The cross-region delete must not have touched the real workspace.
        assertEquals(workspace.getWorkspaceId(),
                service.describeWorkspace(US_EAST_1, workspace.getWorkspaceId()).getWorkspaceId());
    }

    @Test
    void listWorkspacesFiltersByAliasPrefix() {
        service.createWorkspace(US_EAST_1, "prod-metrics", null, null);
        service.createWorkspace(US_EAST_1, "prod-traces", null, null);
        service.createWorkspace(US_EAST_1, "staging-metrics", null, null);

        assertEquals(2, service.listWorkspaces(US_EAST_1, "prod-", null, null).items().size());
        assertEquals(3, service.listWorkspaces(US_EAST_1, null, null, null).items().size());
        assertEquals(0, service.listWorkspaces(US_EAST_1, "missing", null, null).items().size());
    }

    @Test
    void aliasesAreStrippedOnCreateUpdateAndListFilter() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, " prod ", null, null);
        assertEquals("prod", workspace.getAlias());

        // AWS strips the filter value too, so " prod " round-trips against a "prod" alias.
        assertEquals(1, service.listWorkspaces(US_EAST_1, " prod ", null, null).items().size());

        service.updateWorkspaceAlias(US_EAST_1, workspace.getWorkspaceId(), "  renamed  ");
        assertEquals("renamed",
                service.describeWorkspace(US_EAST_1, workspace.getWorkspaceId()).getAlias());
    }

    @Test
    void listWorkspacesPaginates() {
        service.createWorkspace(US_EAST_1, "a", null, null);
        service.createWorkspace(US_EAST_1, "b", null, null);
        service.createWorkspace(US_EAST_1, "c", null, null);

        PaginatedResult<PrometheusWorkspace> firstPage =
                service.listWorkspaces(US_EAST_1, null, 2, null);
        assertEquals(2, firstPage.items().size());
        assertNotNull(firstPage.nextToken());

        PaginatedResult<PrometheusWorkspace> secondPage =
                service.listWorkspaces(US_EAST_1, null, 2, firstPage.nextToken());
        assertEquals(1, secondPage.items().size());
        assertNull(secondPage.nextToken());
    }

    @Test
    void listWorkspacesDefaultsToPagesOf100() {
        // Stored as they are, as a Region's quota stops an account from creating this many.
        @SuppressWarnings("unchecked")
        StorageBackend<String, PrometheusWorkspace> workspaces =
                (StorageBackend<String, PrometheusWorkspace>) backendsByFile.get("aps-workspaces.json");
        for (int i = 0; i < 101; i++) {
            PrometheusWorkspace workspace = new PrometheusWorkspace();
            workspace.setWorkspaceId("ws-bulk-" + i);
            workspace.setAlias("bulk-" + i);
            workspaces.put(US_EAST_1 + "::" + workspace.getWorkspaceId(), workspace);
        }

        PaginatedResult<PrometheusWorkspace> page = service.listWorkspaces(US_EAST_1, null, null, null);
        assertEquals(100, page.items().size());
        assertNotNull(page.nextToken());
    }

    @Test
    void listWorkspacesRejectsZeroMaxResultsWithValidationException() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.listWorkspaces(US_EAST_1, null, 0, null));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void updateWorkspaceAliasPersists() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "old-alias", null, null);
        service.updateWorkspaceAlias(US_EAST_1, workspace.getWorkspaceId(), "new-alias");
        assertEquals("new-alias",
                service.describeWorkspace(US_EAST_1, workspace.getWorkspaceId()).getAlias());
    }

    @Test
    void tagHandlerRoundTripsTagsByArn() {
        PrometheusWorkspace workspace =
                service.createWorkspace(US_EAST_1, "tagged", Map.of("env", "test"), null);
        String arn = workspace.getArn();

        assertEquals("aps", service.serviceKey());
        assertEquals(Map.of("env", "test"), service.listTags(US_EAST_1, arn));

        service.tagResource(US_EAST_1, arn, Map.of("team", "devops"));
        assertEquals(Map.of("env", "test", "team", "devops"), service.listTags(US_EAST_1, arn));

        service.untagResource(US_EAST_1, arn, List.of("env"));
        assertEquals(Map.of("team", "devops"), service.listTags(US_EAST_1, arn));
    }

    @Test
    void tagOperationsAreScopedToTheRequestRegion() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "tagged", null, null);

        // A tag call served by another region must not see (or mutate) this workspace.
        AwsException ex = assertThrows(AwsException.class,
                () -> service.tagResource(EU_WEST_1, workspace.getArn(), Map.of("team", "devops")));
        assertEquals("ValidationException", ex.getErrorCode());
        assertTrue(service.listTags(US_EAST_1, workspace.getArn()).isEmpty());
    }

    @Test
    void tagResourceRejectsReservedAwsKeyPrefix() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "tagged", null, null);

        AwsException ex = assertThrows(AwsException.class,
                () -> service.tagResource(US_EAST_1, workspace.getArn(), Map.of("aws:cloudformation:stack", "x")));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void tagHandlerUnknownWorkspaceArnThrowsResourceNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.listTags(US_EAST_1, "arn:aws:aps:us-east-1:000000000000:workspace/ws-missing"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void tagHandlerMalformedArnThrowsValidationException() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.listTags(US_EAST_1, "arn:aws:aps:us-east-1:000000000000:workspace"));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    private String workspaceWithNamespace(String namespaceName) {
        String workspaceId = service.createWorkspace(US_EAST_1, "rules", null, null).getWorkspaceId();
        service.createRuleGroupsNamespace(US_EAST_1, workspaceId, namespaceName, RULES, null);
        return workspaceId;
    }

    @Test
    void createRuleGroupsNamespaceIsActiveWithArnAndRoundTripsData() {
        String workspaceId = service.createWorkspace(US_EAST_1, "rules", null, null).getWorkspaceId();

        RuleGroupsNamespace namespace = service.createRuleGroupsNamespace(
                US_EAST_1, workspaceId, "alerts", RULES, Map.of("team", "devops"));

        assertEquals("alerts", namespace.getName());
        assertEquals("ACTIVE", namespace.getStatus());
        assertEquals("arn:aws:aps:us-east-1:000000000000:rulegroupsnamespace/" + workspaceId + "/alerts",
                namespace.getArn());
        assertEquals(RULES, namespace.getEncodedData());
        assertNotNull(namespace.getCreatedAt());
        assertNotNull(namespace.getModifiedAt());
        assertEquals("devops", namespace.getTags().get("team"));
    }

    @Test
    void createRuleGroupsNamespaceUnknownWorkspaceThrowsResourceNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.createRuleGroupsNamespace(US_EAST_1, "ws-missing", "alerts", RULES, null));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void createRuleGroupsNamespaceRejectsDuplicateNameWithConflict() {
        String workspaceId = workspaceWithNamespace("alerts");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.createRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts", RULES, null));
        assertEquals("ConflictException", ex.getErrorCode());
        assertEquals(409, ex.getHttpStatus());
    }

    @Test
    void createRuleGroupsNamespaceRejectsMissingData() {
        String workspaceId = service.createWorkspace(US_EAST_1, "rules", null, null).getWorkspaceId();

        AwsException ex = assertThrows(AwsException.class, () ->
                service.createRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts", null, null));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void putRuleGroupsNamespaceReplacesTheStoredData() {
        String workspaceId = workspaceWithNamespace("alerts");
        String updated = Base64.getEncoder().encodeToString(
                "groups:\n- name: updated\n  rules: []\n".getBytes(StandardCharsets.UTF_8));

        service.putRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts", updated);

        assertEquals(updated,
                service.describeRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts").getEncodedData());
    }

    @Test
    void putRuleGroupsNamespaceUnknownNameThrowsResourceNotFound() {
        String workspaceId = workspaceWithNamespace("alerts");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.putRuleGroupsNamespace(US_EAST_1, workspaceId, "missing", RULES));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void listRuleGroupsNamespacesFiltersByNamePrefixAndPaginates() {
        String workspaceId = workspaceWithNamespace("prod-alerts");
        service.createRuleGroupsNamespace(US_EAST_1, workspaceId, "prod-records", RULES, null);
        service.createRuleGroupsNamespace(US_EAST_1, workspaceId, "staging-alerts", RULES, null);

        assertEquals(3, service.listRuleGroupsNamespaces(US_EAST_1, workspaceId, null, null, null)
                .items().size());
        assertEquals(2, service.listRuleGroupsNamespaces(US_EAST_1, workspaceId, "prod-", null, null)
                .items().size());

        PaginatedResult<RuleGroupsNamespace> firstPage =
                service.listRuleGroupsNamespaces(US_EAST_1, workspaceId, null, 2, null);
        assertEquals(2, firstPage.items().size());
        assertNotNull(firstPage.nextToken());
        assertEquals(1, service.listRuleGroupsNamespaces(US_EAST_1, workspaceId, null, 2,
                firstPage.nextToken()).items().size());
    }

    @Test
    void ruleGroupsNamespacesAreScopedToTheirWorkspace() {
        String workspaceId = workspaceWithNamespace("alerts");
        String otherWorkspaceId =
                service.createWorkspace(US_EAST_1, "other", null, null).getWorkspaceId();

        assertEquals(0, service.listRuleGroupsNamespaces(US_EAST_1, otherWorkspaceId, null, null, null)
                .items().size());
        AwsException ex = assertThrows(AwsException.class, () ->
                service.describeRuleGroupsNamespace(US_EAST_1, otherWorkspaceId, "alerts"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals("alerts",
                service.describeRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts").getName());
    }

    @Test
    void deleteRuleGroupsNamespaceThenDescribeThrowsResourceNotFound() {
        String workspaceId = workspaceWithNamespace("alerts");

        service.deleteRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.describeRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void deleteWorkspaceRemovesItsRuleGroupsNamespaces() {
        String workspaceId = workspaceWithNamespace("alerts");
        service.createRuleGroupsNamespace(US_EAST_1, workspaceId, "records", RULES, null);

        service.deleteWorkspace(US_EAST_1, workspaceId);

        assertTrue(backendsByFile.get("aps-rule-groups-namespaces.json").scan(k -> true).isEmpty());
    }

    @Test
    void createRuleGroupsNamespaceRejectsNamesThatBreakPathAddressing() {
        String workspaceId = service.createWorkspace(US_EAST_1, "rules", null, null).getWorkspaceId();

        for (String invalid : List.of("nested/name", "", "!!!", "x".repeat(129))) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    service.createRuleGroupsNamespace(US_EAST_1, workspaceId, invalid, RULES, null));
            assertEquals("ValidationException", ex.getErrorCode(), "name: " + invalid);
            assertEquals(400, ex.getHttpStatus());
        }
    }

    @Test
    void tagHandlerRejectsArnsFromAnotherAccountOrRegion() {
        String workspaceId = service.createWorkspace(US_EAST_1, "rules", null, null).getWorkspaceId();
        service.createRuleGroupsNamespace(US_EAST_1, workspaceId, "alerts", RULES, null);

        String foreignAccount = "arn:aws:aps:us-east-1:999999999999:rulegroupsnamespace/"
                + workspaceId + "/alerts";
        AwsException byAccount = assertThrows(AwsException.class,
                () -> service.listTags(US_EAST_1, foreignAccount));
        assertEquals("ValidationException", byAccount.getErrorCode());

        String foreignRegion = "arn:aws:aps:eu-west-1:000000000000:rulegroupsnamespace/"
                + workspaceId + "/alerts";
        AwsException byRegion = assertThrows(AwsException.class,
                () -> service.listTags(US_EAST_1, foreignRegion));
        assertEquals("ValidationException", byRegion.getErrorCode());

        String foreignService = "arn:aws:ecs:us-east-1:000000000000:rulegroupsnamespace/"
                + workspaceId + "/alerts";
        AwsException byService = assertThrows(AwsException.class,
                () -> service.listTags(US_EAST_1, foreignService));
        assertEquals("ValidationException", byService.getErrorCode());
    }

    @Test
    void tagHandlerRoundTripsRuleGroupsNamespaceTagsByArn() {
        String workspaceId = service.createWorkspace(US_EAST_1, "rules", null, null).getWorkspaceId();
        String arn = service.createRuleGroupsNamespace(
                US_EAST_1, workspaceId, "alerts", RULES, Map.of("env", "test")).getArn();

        assertEquals(Map.of("env", "test"), service.listTags(US_EAST_1, arn));

        service.tagResource(US_EAST_1, arn, Map.of("team", "devops"));
        assertEquals(Map.of("env", "test", "team", "devops"), service.listTags(US_EAST_1, arn));

        service.untagResource(US_EAST_1, arn, List.of("env"));
        assertEquals(Map.of("team", "devops"), service.listTags(US_EAST_1, arn));
    }

    /**
     * IAM's tag lookup reads the tags of the workspace or the rule groups namespace whose ARN it is given, as tag calls
     * leave them; nothing for an ARN of another account or Region, of no such resource, or of another service.
     */
    @Test
    void storedTagsAreTheTagsOfTheWorkspaceOrTheNamespaceTheArnNames() {
        PrometheusWorkspace workspace = service.createWorkspace(US_EAST_1, "tagged", Map.of("env", "test"), null);
        String namespace = service.createRuleGroupsNamespace(US_EAST_1, workspace.getWorkspaceId(), "alerts", RULES,
                Map.of("env", "test")).getArn();
        for (String arn : List.of(workspace.getArn(), namespace)) {
            service.tagResource(US_EAST_1, arn, Map.of("team", "metrics"));
            service.untagResource(US_EAST_1, arn, List.of("env"));

            assertEquals("aps", service.namespace());
            assertEquals(Map.of("team", "metrics"), service.storedTags(arn));
            assertEquals(Map.of(), service.storedTags(arn.replace(":000000000000:", ":111122223333:")));
            assertEquals(Map.of(), service.storedTags(arn.replace(":" + US_EAST_1 + ":", ":" + EU_WEST_1 + ":")));
            assertEquals(Map.of(), service.storedTags(arn + "0"));
            assertEquals(Map.of(), service.storedTags(arn.replace(":aps:", ":ecs:")));
        }
        assertEquals(Map.of(), service.storedTags("arn:aws:aps:us-east-1:000000000000:scraper/s-1"));
    }
}
