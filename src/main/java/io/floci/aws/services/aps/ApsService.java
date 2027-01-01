package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonDocuments;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.AlertManagerDefinition;
import io.floci.aws.services.aps.model.AnomalyDetector;
import io.floci.aws.services.aps.model.LabelSetLimit;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.floci.aws.services.aps.model.RuleGroupsNamespace;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.aps.model.WorkspaceConfiguration;
import io.floci.aws.services.aps.model.WorkspacePolicy;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServicePrincipalKeys;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * AMP's control plane. A workspace's rule groups namespaces, alert manager definition and configuration are stored here
 * and run by Cortex, the workspace being Cortex's tenant {@code <accountId>_<workspaceId>}: a namespace or definition
 * is handed to Cortex before it is stored, so one Cortex refuses is refused with Cortex's reason, as AMP refuses a
 * malformed one at once; a configuration is Cortex's runtime configuration for the tenant.
 *
 * <p>Cortex is started by the first namespace or definition written, or the first data-plane request. One that cannot
 * be started leaves the write stored as before Cortex ran it, and whenever a Cortex starts, the first use of it hands it
 * everything stored, in every account, marking a namespace or definition it refuses failed with its reason. Every
 * hand-over runs under this service's lock, which is always taken before the Cortex manager's, never after.
 */
@ApplicationScoped
public class ApsService implements TagHandler, StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(ApsService.class);
    // AMP's ListWorkspacesRequest declares maxResults with a default of 100 and a maximum of 1000.
    private static final int DEFAULT_PAGE = 100;
    private static final int MAX_PAGE = 1000;
    private static final int MAX_NAMESPACE_NAME_LENGTH = 128;
    private static final Pattern NAMESPACE_NAME = Pattern.compile(".*[0-9A-Za-z][-.0-9A-Z_a-z]*.*");
    /** AMP's IAM namespace, which its ARNs name too. */
    static final String NAMESPACE = "aps";
    private static final String WORKSPACE_PREFIX = "workspace/";
    /**
     * The start of the key of a CreateWorkspace answer kept for its client token, in the workspaces' store. Request
     * regions cannot contain ':', keeping these outside every workspace's key.
     */
    private static final String WORKSPACE_REQUEST_PREFIX = ":CreateWorkspace::";
    private static final String NAMESPACE_PREFIX = "rulegroupsnamespace/";
    private static final String ACTIVE = "ACTIVE";
    private static final String CREATION_FAILED = "CREATION_FAILED";
    private static final String UPDATE_FAILED = "UPDATE_FAILED";
    /** The revision ID PutResourcePolicy takes for a workspace that has no resource policy yet. */
    private static final String NO_POLICY = "NO_POLICY";
    private static final String UPDATE_LOGGING = "UpdateLoggingConfiguration";
    private static final String DELETE_LOGGING = "DeleteLoggingConfiguration";
    private static final String UPDATE_QUERY_LOGGING = "UpdateQueryLoggingConfiguration";
    private static final String DELETE_QUERY_LOGGING = "DeleteQueryLoggingConfiguration";
    private static final String PUT_POLICY = "PutResourcePolicy";
    private static final String DELETE_POLICY = "DeleteResourcePolicy";
    private static final String CREATE_NAMESPACE = "CreateRuleGroupsNamespace";
    private static final String PUT_NAMESPACE = "PutRuleGroupsNamespace";
    private static final String DELETE_NAMESPACE = "DeleteRuleGroupsNamespace";
    private static final String CREATE_DEFINITION = "CreateAlertManagerDefinition";
    private static final String PUT_DEFINITION = "PutAlertManagerDefinition";
    private static final String DELETE_DEFINITION = "DeleteAlertManagerDefinition";
    private static final String UPDATE_ALIAS = "UpdateWorkspaceAlias";
    private static final String UPDATE_CONFIGURATION = "UpdateWorkspaceConfiguration";
    /** Where a DeleteWorkspace receipt is kept: apart from the workspace's own receipts, which go with it. */
    private static final String WORKSPACE_DELETE_PREFIX = ":DeleteWorkspace::";
    private static final String LABEL_SET = "limitsPerLabelSet.labelSet";
    private static final String RESOURCE_ARN = "resourceArn";
    /** The label names a label set may use (the model's pattern for a LabelSet key). */
    private static final Pattern LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
    /** The metric names a {@code __name__} label set may give (the model's documentation of LabelSet). */
    private static final Pattern METRIC_NAME = Pattern.compile("[a-zA-Z_:][a-zA-Z0-9_:]*");

    private final StorageBackend<String, PrometheusWorkspace> storage;
    private final StorageBackend<String, RuleGroupsNamespace> namespaceStorage;
    private final RegionResolver regionResolver;
    private final ApsEndpointFormatter endpoints;
    private final TlsCertificateManager certificates;
    private final StorageBackend<String, AlertManagerDefinition> definitionStorage;
    private final StorageBackend<String, WorkspaceConfiguration> configurationStorage;
    private final StorageBackend<String, WorkspacePolicy> policyStorage;
    // Keeps the principals a workspace policy names by unique id; none outside a running emulator.
    private IamService iamService;
    /** The token of each workspace's last delete of a configuration or policy, so a retry of it answers the same. */
    private final StorageBackend<String, RequestReceipt> receipts;
    /**
     * The tenants of deleted workspaces a Cortex that keeps what it holds has still to delete, each under its own name:
     * kept from the start of a workspace's delete until Cortex deletes its tenant, so one deleted while no Cortex ran,
     * or that Cortex failed to delete, is deleted by the next Cortex handed everything. Kept as the workspaces are, so
     * a restart keeps them too.
     */
    private final StorageBackend<String, String> tenantsToDelete;
    private final ApsLoggingStore logging;
    /** The scrapers, which this service tags as it tags the other AMP resources. */
    private final ApsScraperStore scrapers;
    /** The anomaly detectors, which this service tags, and deletes with their workspace. */
    private final ApsAnomalyDetectorStore detectors;
    /** Whether the calling account has the log group of a name in a Region. */
    private final BiPredicate<String, String> logGroups;
    private final CortexAdminClient cortex;
    private final Supplier<String> flociEndpoint;
    /** The keys standing for AMP acting for a workspace, which its Alertmanager signs SNS publishes with. */
    private final ServicePrincipalKeys servicePrincipalKeys;
    /** The generation of the Cortex last handed everything stored; -1 when the current one is still to be. */
    private volatile long synced = -1;
    /**
     * Namespaces Cortex failed a change of part way, so it may hold them otherwise than stored: the next time Cortex is
     * used, it is handed each as stored, and one stored nowhere is deleted from it. Guarded by this service.
     */
    private final Set<TenantNamespace> unsettledNamespaces = new HashSet<>();
    /** Tenants whose alert manager definition Cortex failed a change of, settled as namespaces are. */
    private final Set<String> unsettledDefinitions = new HashSet<>();

    /** A tenant's rule groups namespace as Cortex holds it. */
    private record TenantNamespace(String tenant, String name) {
    }

    @Inject
    public ApsService(StorageFactory storageFactory, RegionResolver regionResolver, EmulatorConfig config,
                      TlsCertificateManager certificates, CortexAdminClient cortex,
                      ContainerReachableEndpoint flociEndpoint, ApsLoggingStore logging,
                      CloudWatchLogsService logsService, ApsScraperStore scrapers,
                      ApsAnomalyDetectorStore detectors, ApsAlertManagerKeys servicePrincipalKeys,
                      IamService iamService) {
        this(storageFactory, regionResolver, config, certificates, cortex, flociEndpoint, logging, logsService,
                scrapers, detectors, servicePrincipalKeys);
        this.iamService = iamService;
    }

    public ApsService(StorageFactory storageFactory, RegionResolver regionResolver, EmulatorConfig config,
                      TlsCertificateManager certificates, CortexAdminClient cortex,
                      ContainerReachableEndpoint flociEndpoint, ApsLoggingStore logging,
                      CloudWatchLogsService logsService, ApsScraperStore scrapers,
                      ApsAnomalyDetectorStore detectors, ApsAlertManagerKeys servicePrincipalKeys) {
        this(storageFactory, regionResolver, ApsEndpointFormatter.from(config), certificates, cortex,
                flociEndpoint::baseUrl, logging, logsService::logGroupExists, scrapers, detectors,
                servicePrincipalKeys);
    }

    /**
     * Reads Floci's endpoint as Cortex reaches it, where alert manager definitions publish to SNS, from
     * {@code flociEndpoint}, with logging configurations of its own and no log group in any account.
     */
    ApsService(StorageFactory storageFactory, RegionResolver regionResolver, ApsEndpointFormatter endpoints,
               TlsCertificateManager certificates, CortexAdminClient cortex, Supplier<String> flociEndpoint) {
        this(storageFactory, regionResolver, endpoints, certificates, cortex, flociEndpoint,
                new ApsLoggingStore(storageFactory), (name, groupRegion) -> false);
    }

    /**
     * As the one above, with the logging configurations in {@code logging} and {@code logGroups} telling whether the
     * calling account has a log group of a name in a Region.
     */
    ApsService(StorageFactory storageFactory, RegionResolver regionResolver, ApsEndpointFormatter endpoints,
               TlsCertificateManager certificates, CortexAdminClient cortex, Supplier<String> flociEndpoint,
               ApsLoggingStore logging, BiPredicate<String, String> logGroups) {
        this(storageFactory, regionResolver, endpoints, certificates, cortex, flociEndpoint, logging, logGroups,
                new ApsScraperStore(storageFactory));
    }

    /** As the one above, with the scrapers in {@code scrapers}. */
    ApsService(StorageFactory storageFactory, RegionResolver regionResolver, ApsEndpointFormatter endpoints,
               TlsCertificateManager certificates, CortexAdminClient cortex, Supplier<String> flociEndpoint,
               ApsLoggingStore logging, BiPredicate<String, String> logGroups, ApsScraperStore scrapers) {
        this(storageFactory, regionResolver, endpoints, certificates, cortex, flociEndpoint, logging, logGroups,
                scrapers, new ApsAnomalyDetectorStore(storageFactory));
    }

    /** As the one above, with the anomaly detectors in {@code detectors}. */
    ApsService(StorageFactory storageFactory, RegionResolver regionResolver, ApsEndpointFormatter endpoints,
               TlsCertificateManager certificates, CortexAdminClient cortex, Supplier<String> flociEndpoint,
               ApsLoggingStore logging, BiPredicate<String, String> logGroups, ApsScraperStore scrapers,
               ApsAnomalyDetectorStore detectors) {
        this(storageFactory, regionResolver, endpoints, certificates, cortex, flociEndpoint, logging, logGroups,
                scrapers, detectors, new ServicePrincipalKeys());
    }

    /** As the one above, with the keys AMP's Alertmanager signs with in {@code servicePrincipalKeys}. */
    ApsService(StorageFactory storageFactory, RegionResolver regionResolver, ApsEndpointFormatter endpoints,
               TlsCertificateManager certificates, CortexAdminClient cortex, Supplier<String> flociEndpoint,
               ApsLoggingStore logging, BiPredicate<String, String> logGroups, ApsScraperStore scrapers,
               ApsAnomalyDetectorStore detectors, ServicePrincipalKeys servicePrincipalKeys) {
        this.storage = storageFactory.create("aps", "aps-workspaces.json",
                new TypeReference<Map<String, PrometheusWorkspace>>() {});
        this.namespaceStorage = storageFactory.create("aps", "aps-rule-groups-namespaces.json",
                new TypeReference<Map<String, RuleGroupsNamespace>>() {});
        this.definitionStorage = storageFactory.create("aps", "aps-alert-manager-definitions.json",
                new TypeReference<Map<String, AlertManagerDefinition>>() {});
        this.configurationStorage = storageFactory.create("aps", "aps-workspace-configurations.json",
                new TypeReference<Map<String, WorkspaceConfiguration>>() {});
        this.policyStorage = storageFactory.create("aps", "aps-resource-policies.json",
                new TypeReference<Map<String, WorkspacePolicy>>() {});
        this.receipts = storageFactory.create("aps", "aps-request-receipts.json",
                new TypeReference<Map<String, RequestReceipt>>() {});
        this.tenantsToDelete = storageFactory.create("aps", "aps-cortex-tenants-to-delete.json",
                new TypeReference<Map<String, String>>() {});
        this.logging = logging;
        this.scrapers = scrapers;
        this.detectors = detectors;
        this.logGroups = logGroups;
        this.regionResolver = regionResolver;
        this.endpoints = endpoints;
        this.certificates = certificates;
        this.cortex = cortex;
        this.flociEndpoint = flociEndpoint;
        this.servicePrincipalKeys = servicePrincipalKeys;
    }

    public PrometheusWorkspace createWorkspace(String region, String alias, Map<String, String> tags,
                                               String kmsKeyArn) {
        return createWorkspace(region, alias, tags, kmsKeyArn, null);
    }

    public PrometheusWorkspace createWorkspace(String region, String alias, Map<String, String> tags,
                                               String kmsKeyArn, String clientToken) {
        return createWorkspace(region, alias, tags, kmsKeyArn, clientToken, () -> ApsWorkspaceKeys.Grants.NONE);
    }

    /**
     * As above, running {@code created} for a workspace about to be stored, after a retry of an earlier create has been
     * answered and right before the workspace is stored, so it runs once for each workspace and one it refuses stores
     * nothing: the requests AMP makes to AWS KMS for a workspace's customer managed key, the grant among them. The
     * workspace keeps the grants it answers, whose retirement runs if the workspace cannot be stored.
     */
    PrometheusWorkspace createWorkspace(String region, String alias, Map<String, String> tags,
                                        String kmsKeyArn, String clientToken,
                                        Supplier<ApsWorkspaceKeys.Grants> created) {
        PrometheusWorkspace workspace = recordWorkspace(region, alias, tags, kmsKeyArn, clientToken, created);
        coverEndpointHost(region);
        return workspace;
    }

    /**
     * Has the server certificate name the Region's workspace endpoint host, so a client that verifies
     * TLS accepts the {@code prometheusEndpoint} it was given. Blocks until the HTTPS listener has
     * switched certificates, so it runs with no lock held.
     */
    private void coverEndpointHost(String region) {
        if (endpoints.servesOwnHost()) {
            certificates.ensureHost(endpoints.host(region));
        }
    }

    // ponytail: serialize token claims; use per-token locks if workspace-create throughput matters.
    private synchronized PrometheusWorkspace recordWorkspace(String region, String alias, Map<String, String> tags,
                                                             String kmsKeyArn, String clientToken,
                                                             Supplier<ApsWorkspaceKeys.Grants> created) {
        if (clientToken != null) {
            ApsRequestShapes.checkClientToken("CreateWorkspace", clientToken);
        }
        Map<String, String> requestedTags = tags != null ? tags : Map.of();
        if (clientToken != null) {
            PrometheusWorkspace receipt = storage.get(workspaceRequestKey(region, clientToken)).orElse(null);
            if (receipt != null) {
                if (!Objects.equals(stripAlias(alias), receipt.getAlias())
                        || !Objects.equals(kmsKeyArn, receipt.getKmsKeyArn())
                        || !requestedTags.equals(receipt.getTags())) {
                    throw new AwsException("ConflictException",
                            "clientToken has already been used with different workspace parameters.", 409);
                }
                return copyWorkspace(receipt);
            }
        }
        requireWithinQuota(CortexLimits.WORKSPACES, storage.scan(k -> k.startsWith(keyPrefix(region))).size() + 1L,
                null, null);
        String workspaceId = "ws-" + UUID.randomUUID();
        String arn = regionResolver.buildArn("aps", region, "workspace/" + workspaceId);

        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(workspaceId);
        workspace.setAlias(stripAlias(alias));
        workspace.setArn(arn);
        // Real AMP answers the create 202 with status CREATING; the emulator provisions nothing,
        // so the workspace is ACTIVE from birth and the terraform/pulumi provider's create waiter
        // (Pending CREATING, Target ACTIVE) completes on its first DescribeWorkspace poll.
        workspace.setStatus("ACTIVE");
        workspace.setPrometheusEndpoint(endpoints.format(workspaceId, region));
        workspace.setCreatedAt(Instant.now());
        workspace.setKmsKeyArn(kmsKeyArn);
        workspace.setTags(tags);

        // Made last, so nothing but the store follows it, and undone if anything after it fails.
        ApsWorkspaceKeys.Grants grants = created.get();
        PrometheusWorkspace response;
        try {
            workspace.setKmsGrantIds(grants.ids().isEmpty() ? null : grants.ids());
            response = clientToken != null ? copyWorkspace(workspace) : workspace;
            if (clientToken != null) {
                // One commit keeps the receipt and resource together in snapshots and WAL replay.
                storage.putAllAtomically(Map.of(key(region, workspaceId), workspace,
                        workspaceRequestKey(region, clientToken), response));
            } else {
                storage.put(key(region, workspaceId), workspace);
            }
        } catch (RuntimeException e) {
            try {
                grants.retire().run();
            } catch (RuntimeException undone) {
                e.addSuppressed(undone);
            }
            throw e;
        }
        LOG.infov("Created AMP workspace: {0} in {1}", workspaceId, region);
        return clientToken != null ? copyWorkspace(response) : workspace;
    }

    private static PrometheusWorkspace copyWorkspace(PrometheusWorkspace source) {
        PrometheusWorkspace copy = new PrometheusWorkspace();
        copy.setWorkspaceId(source.getWorkspaceId());
        copy.setAlias(source.getAlias());
        copy.setAliasClientToken(source.getAliasClientToken());
        copy.setArn(source.getArn());
        copy.setStatus(source.getStatus());
        copy.setPrometheusEndpoint(source.getPrometheusEndpoint());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setKmsKeyArn(source.getKmsKeyArn());
        copy.setKmsGrantIds(source.getKmsGrantIds());
        copy.setTags(source.getTags());
        return copy;
    }

    public PrometheusWorkspace describeWorkspace(String region, String workspaceId) {
        return storage.get(key(region, workspaceId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Workspace not found: " + workspaceId, 404));
    }

    /**
     * The workspace a Prometheus-compatible API's request names by {@code workspaceId} in {@code region}: the caller's
     * of that id, or else the one another account holds ({@link #heldInAnyAccount}) when {@code shared} accepts it, as
     * AMP lets the caller use it for what the workspace's policy can give. ResourceNotFoundException otherwise.
     */
    public PrometheusWorkspace reachedWorkspace(String region, String workspaceId,
                                                Predicate<PrometheusWorkspace> shared) {
        // Read in place, as the other account's is: a read that moves a record from before accounts into the caller's
        // account would take another account's workspace from it.
        return AccountAwareStorageBackend.readInAccount(storage, regionResolver.getAccountId(), key(region, workspaceId))
                .or(() -> heldInAnyAccount(region, workspaceId).filter(shared))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Workspace not found: " + workspaceId, 404));
    }

    /**
     * The workspace of {@code workspaceId} in {@code region} whichever account holds it, read in place, as a
     * Prometheus-compatible API names it by its id alone and AMP lets callers of other accounts use it ("allow-list
     * non-workspace owner to perform any actions using Prometheus-compatible APIs", AMP's launch of resource-based
     * policies). AMP mints a workspace's id, so at most one account holds it.
     */
    public Optional<PrometheusWorkspace> heldInAnyAccount(String region, String workspaceId) {
        return AccountAwareStorageBackend.entryInAnyAccount(storage, regionResolver.getDefaultAccountId(),
                key(region, workspaceId), workspace -> true).map(AccountEntry::value);
    }

    /**
     * Runs {@code action} while the workspace exists, under this service's lock, which DeleteWorkspace holds while it
     * deletes what the workspace holds: what {@code action} stores in the workspace is deleted with it, or the workspace
     * is already gone and {@code action} does not run.
     */
    public synchronized <T> T whileWorkspaceExists(String region, String workspaceId, Supplier<T> action) {
        describeWorkspace(region, workspaceId);
        return action.get();
    }

    // The alias parameter is a prefix filter, not an exact match: the terraform provider's
    // aws_prometheus_workspaces data source exposes it as alias_prefix.
    public PaginatedResult<PrometheusWorkspace> listWorkspaces(String region, String aliasPrefix,
                                                               Integer maxResults, String nextToken) {
        String prefix = stripAlias(aliasPrefix);
        String regionPrefix = keyPrefix(region);
        List<PrometheusWorkspace> all = storage.scan(k -> k.startsWith(regionPrefix)).stream()
                .filter(w -> prefix == null || prefix.isEmpty()
                        || (w.getAlias() != null && w.getAlias().startsWith(prefix)))
                .toList();
        return ApsRequestShapes.page(all, PrometheusWorkspace::getWorkspaceId, maxResults, nextToken,
                DEFAULT_PAGE, MAX_PAGE);
    }

    /**
     * Deletes the workspace with everything in it, and has Cortex delete its tenant's rule groups, alert manager and
     * samples. AMP deletes a workspace's data in the background ("permanently deleted within one month", the model's
     * DeleteWorkspace), so what Cortex fails to delete is logged, not answered. A Cortex that keeps what it holds is
     * not started for it: the next one handed everything deletes the tenant, as it does one Cortex failed. A retry of a
     * delete that succeeded, by its {@code clientToken}, answers the same though the workspace is gone: its receipt is
     * kept apart from the workspace's. The token reused for another workspace is a ConflictException.
     */
    public synchronized void deleteWorkspace(String region, String workspaceId, String clientToken) {
        if (clientToken == null) {
            removeWorkspace(region, workspaceId);
            return;
        }
        ApsRequestShapes.checkClientToken("DeleteWorkspace", clientToken);
        String key = key(region, workspaceId);
        once(WORKSPACE_DELETE_PREFIX + region + "::" + clientToken, workspaceId, () -> {
            removeWorkspace(region, workspaceId);
            return new RequestReceipt();
        }, new Recovery(() -> storage.get(key).map(PrometheusWorkspace::getWorkspaceId).orElse(null),
                before -> before != null && storage.get(key).isEmpty() ? new RequestReceipt() : null));
    }

    public void deleteWorkspace(String region, String workspaceId) {
        deleteWorkspace(region, workspaceId, null);
    }

    private void removeWorkspace(String region, String workspaceId) {
        PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
        String tenant = tenant(workspace);
        // Kept before the workspace goes, so a stop in between cannot lose its samples, which Cortex lists nowhere.
        if (cortex.keepsData()) {
            tenantsToDelete.put(tenant, tenant);
        }
        String namespacePrefix = namespaceKeyPrefix(region, workspaceId);
        List<String> namespaces = new ArrayList<>();
        for (RuleGroupsNamespace namespace : namespaceStorage.scan(k -> k.startsWith(namespacePrefix))) {
            namespaceStorage.delete(namespaceKey(region, workspaceId, namespace.getName()));
            namespaces.add(namespace.getName());
        }
        definitionStorage.delete(key(region, workspaceId));
        configurationStorage.delete(key(region, workspaceId));
        logging.logging().delete(key(region, workspaceId));
        logging.queryLogging().delete(key(region, workspaceId));
        policyStorage.delete(key(region, workspaceId));
        // Their evaluations find them gone and stop; what they wrote goes with the tenant's samples.
        detectors.deleteWorkspace(region, workspaceId);
        String receiptPrefix = key(region, workspaceId) + "::";
        receipts.deleteAllAtomically(receipts.keys().stream().filter(k -> k.startsWith(receiptPrefix))
                .collect(Collectors.toSet()));
        storage.delete(key(region, workspaceId));
        servicePrincipalKeys.revoke(workspace.getArn(), AwsArnUtils.parse(workspace.getArn()).accountId());
        LOG.infov("Deleted AMP workspace: {0} in {1}", workspaceId, region);
        if (!cortex.isStarted()) {
            return;
        }
        // The workspace is gone whatever Cortex does, as AMP deletes a workspace's data in the background: what Cortex
        // fails to delete of its rules and alert manager is deleted the next time Cortex is used.
        try {
            Optional<String> url = connected();
            if (url.isPresent()) {
                boolean deleted = cortex.deleteTenant(url.get(), tenant);
                writeRuntimeConfig();
                if (deleted) {
                    if (cortex.keepsData()) {
                        tenantsToDelete.delete(tenant);
                    }
                    return;
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Cortex did not delete AMP workspace {0}: {1}", workspaceId, e.getMessage());
        }
        for (String name : namespaces) {
            unsettle(new TenantNamespace(tenant, name));
        }
        unsettleDefinition(tenant);
    }

    public void updateWorkspaceAlias(String region, String workspaceId, String alias) {
        updateWorkspaceAlias(region, workspaceId, alias, null);
    }

    /**
     * Sets the workspace's alias. A retry of the update, by its {@code clientToken}, changes nothing, so it never
     * undoes a later update; the token reused with another alias is a ConflictException.
     */
    public synchronized void updateWorkspaceAlias(String region, String workspaceId, String alias,
                                                  String clientToken) {
        Map<String, Object> request = new HashMap<>();
        request.put("alias", alias);
        once(region, workspaceId, UPDATE_ALIAS, clientToken, ApsRequestShapes.fingerprint(request), () -> {
            PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
            settlePending(region, workspaceId, UPDATE_ALIAS, workspace.getAliasClientToken(), new RequestReceipt());
            workspace.setAlias(stripAlias(alias));
            workspace.setAliasClientToken(clientToken);
            storage.put(key(region, workspaceId), workspace);
            return new RequestReceipt();
        }, written(() -> storage.get(key(region, workspaceId))
                .filter(workspace -> clientToken.equals(workspace.getAliasClientToken()))
                .map(workspace -> new RequestReceipt())));
    }

    public RuleGroupsNamespace createRuleGroupsNamespace(String region, String workspaceId, String name,
                                                         String encodedData, Map<String, String> tags) {
        return createRuleGroupsNamespace(region, workspaceId, name, encodedData, tags, null);
    }

    /**
     * Creates the namespace. A retry of the create, by its {@code clientToken}, answers what the create answered and
     * changes nothing, however late it comes; the token reused with another request is a ConflictException.
     */
    public synchronized RuleGroupsNamespace createRuleGroupsNamespace(String region, String workspaceId, String name,
                                                                      String encodedData, Map<String, String> tags,
                                                                      String clientToken) {
        if (clientToken == null) {
            return newRuleGroupsNamespace(region, workspaceId, name, encodedData, tags, null);
        }
        Map<String, Object> request = new HashMap<>();
        request.put("name", name);
        request.put("data", encodedData);
        request.put("tags", tags);
        RequestReceipt answer = once(region, workspaceId, CREATE_NAMESPACE, clientToken, digest(request),
                () -> namespaceReceipt(newRuleGroupsNamespace(region, workspaceId, name, encodedData, tags,
                        clientToken)),
                written(() -> namespaceStorage.get(namespaceKey(region, workspaceId, name))
                        .filter(made -> clientToken.equals(made.getCreateClientToken()))
                        .map(ApsService::namespaceReceipt)));
        return namespaceAnswer(region, workspaceId, name, answer);
    }

    private RuleGroupsNamespace newRuleGroupsNamespace(String region, String workspaceId, String name,
                                                      String encodedData, Map<String, String> tags,
                                                      String clientToken) {
        PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
        requireNamespaceName(name);
        ApsRulesFile file = rulesFile(encodedData);
        if (namespaceStorage.get(namespaceKey(region, workspaceId, name)).isPresent()) {
            throw new AwsException("ConflictException",
                    "Rule groups namespace already exists: " + name, 409);
        }
        requireRuleCapacity(region, workspaceId, name, file);
        requireEvaluationIntervals(file, workspaceId);
        connected().ifPresent(url -> requireAccepted(pushNamespace(url, tenant(workspace), name, file,
                ApsRulesFile.NONE)));

        RuleGroupsNamespace namespace = new RuleGroupsNamespace();
        namespace.setName(name);
        namespace.setWorkspaceId(workspaceId);
        namespace.setArn(namespaceArn(region, workspaceId, name));
        namespace.setStatus(ACTIVE);
        namespace.setEncodedData(encodedData);
        Instant now = Instant.now();
        namespace.setCreatedAt(now);
        namespace.setModifiedAt(now);
        namespace.setTags(tags);
        namespace.setCreateClientToken(clientToken);

        namespaceStorage.put(namespaceKey(region, workspaceId, name), namespace);
        LOG.infov("Created AMP rule groups namespace: {0} in workspace {1}", name, workspaceId);
        return namespace;
    }

    public RuleGroupsNamespace describeRuleGroupsNamespace(String region, String workspaceId, String name) {
        describeWorkspace(region, workspaceId);
        return namespaceStorage.get(namespaceKey(region, workspaceId, name))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Rule groups namespace not found: " + name, 404));
    }

    public PaginatedResult<RuleGroupsNamespace> listRuleGroupsNamespaces(String region, String workspaceId,
                                                                         String namePrefix, Integer maxResults,
                                                                         String nextToken) {
        describeWorkspace(region, workspaceId);
        String prefix = namespaceKeyPrefix(region, workspaceId);
        List<RuleGroupsNamespace> all = namespaceStorage.scan(k -> k.startsWith(prefix)).stream()
                .filter(n -> namePrefix == null || namePrefix.isEmpty()
                        || (n.getName() != null && n.getName().startsWith(namePrefix)))
                .toList();
        return ApsRequestShapes.page(all, RuleGroupsNamespace::getName, maxResults, nextToken,
                DEFAULT_PAGE, MAX_PAGE);
    }

    public RuleGroupsNamespace putRuleGroupsNamespace(String region, String workspaceId, String name,
                                                      String encodedData) {
        return putRuleGroupsNamespace(region, workspaceId, name, encodedData, null);
    }

    /**
     * Replaces the namespace's rules file. A retry of the put, by its {@code clientToken}, answers what the put
     * answered and changes nothing, so it never undoes a later put; the token reused with another request is a
     * ConflictException.
     */
    public synchronized RuleGroupsNamespace putRuleGroupsNamespace(String region, String workspaceId, String name,
                                                                   String encodedData, String clientToken) {
        if (clientToken == null) {
            return replaceRuleGroupsNamespace(region, workspaceId, name, encodedData, null);
        }
        Map<String, Object> request = new HashMap<>();
        request.put("name", name);
        request.put("data", encodedData);
        String key = namespaceKey(region, workspaceId, name);
        RequestReceipt answer = once(region, workspaceId, PUT_NAMESPACE, clientToken, digest(request),
                () -> namespaceReceipt(replaceRuleGroupsNamespace(region, workspaceId, name, encodedData, clientToken)),
                written(() -> namespaceStorage.get(key)
                        .filter(changed -> clientToken.equals(changed.getPutClientToken()))
                        .map(ApsService::namespaceReceipt)));
        return namespaceAnswer(region, workspaceId, name, answer);
    }

    private RuleGroupsNamespace replaceRuleGroupsNamespace(String region, String workspaceId, String name,
                                                          String encodedData, String clientToken) {
        requireNamespaceData(encodedData);
        RuleGroupsNamespace namespace = describeRuleGroupsNamespace(region, workspaceId, name);
        ApsRulesFile file = rulesFile(encodedData);
        requireRuleCapacity(region, workspaceId, name, file);
        requireEvaluationIntervals(file, workspaceId);
        PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
        connected().ifPresent(url -> requireAccepted(pushNamespace(url, tenant(workspace), name, file,
                storedRules(namespace))));
        settlePending(region, workspaceId, PUT_NAMESPACE, namespace.getPutClientToken(), namespaceReceipt(namespace));
        namespace.setEncodedData(encodedData);
        namespace.setStatus(ACTIVE);
        namespace.setStatusReason(null);
        namespace.setModifiedAt(Instant.now());
        namespace.setPutClientToken(clientToken);
        namespaceStorage.put(namespaceKey(region, workspaceId, name), namespace);
        return namespace;
    }

    public void deleteRuleGroupsNamespace(String region, String workspaceId, String name) {
        deleteRuleGroupsNamespace(region, workspaceId, name, null);
    }

    /**
     * Deletes the namespace. A retry of a delete that succeeded, by its {@code clientToken}, answers the same and
     * deletes nothing created since.
     */
    public synchronized void deleteRuleGroupsNamespace(String region, String workspaceId, String name,
                                                       String clientToken) {
        String key = namespaceKey(region, workspaceId, name);
        once(region, workspaceId, DELETE_NAMESPACE, clientToken, name, () -> {
            removeRuleGroupsNamespace(region, workspaceId, name);
            return new RequestReceipt();
        }, removal(() -> namespaceStorage.get(key).map(RuleGroupsNamespace::getCreatedAt)));
    }

    private void removeRuleGroupsNamespace(String region, String workspaceId, String name) {
        RuleGroupsNamespace namespace = describeRuleGroupsNamespace(region, workspaceId, name);
        PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
        if (cortex.isStarted()) {
            TenantNamespace held = new TenantNamespace(tenant(workspace), name);
            try {
                Optional<String> url = connected();
                if (url.isPresent()) {
                    cortex.deleteNamespace(url.get(), held.tenant(), held.name());
                } else {
                    // The Cortex that ran it could not be reached: it is deleted the next time Cortex is used.
                    unsettle(held);
                }
            } catch (RuntimeException e) {
                unsettle(held);
                throw e;
            }
        }
        settlePending(region, workspaceId, CREATE_NAMESPACE, namespace.getCreateClientToken(),
                namespaceReceipt(namespace));
        settlePending(region, workspaceId, PUT_NAMESPACE, namespace.getPutClientToken(), namespaceReceipt(namespace));
        namespaceStorage.delete(namespaceKey(region, workspaceId, name));
        LOG.infov("Deleted AMP rule groups namespace: {0} in workspace {1}", name, workspaceId);
    }

    // ── Alert manager definitions ──

    public AlertManagerDefinition createAlertManagerDefinition(String region, String workspaceId,
                                                               String encodedData) {
        return createAlertManagerDefinition(region, workspaceId, encodedData, null);
    }

    /**
     * Creates the workspace's alert manager definition. A retry of the create, by its {@code clientToken}, answers what
     * the create answered and changes nothing, however late it comes; the token reused with another definition is a
     * ConflictException.
     */
    public synchronized AlertManagerDefinition createAlertManagerDefinition(String region, String workspaceId,
                                                                            String encodedData, String clientToken) {
        if (clientToken == null) {
            return newAlertManagerDefinition(region, workspaceId, encodedData, null);
        }
        RequestReceipt answer = once(region, workspaceId, CREATE_DEFINITION, clientToken, definitionDigest(encodedData),
                () -> definitionReceipt(newAlertManagerDefinition(region, workspaceId, encodedData, clientToken)),
                written(() -> definitionStorage.get(key(region, workspaceId))
                        .filter(made -> clientToken.equals(made.getCreateClientToken()))
                        .map(ApsService::definitionReceipt)));
        return definitionAnswer(workspaceId, answer);
    }

    private AlertManagerDefinition newAlertManagerDefinition(String region, String workspaceId, String encodedData,
                                                             String clientToken) {
        PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
        String forCortex = definitionForCortex(workspace, encodedData);
        if (definitionStorage.get(key(region, workspaceId)).isPresent()) {
            throw new AwsException("ConflictException",
                    "An alert manager definition already exists in workspace " + workspaceId, 409);
        }
        connected().ifPresent(url -> requireAccepted(putDefinition(url, tenant(workspace), forCortex)));
        AlertManagerDefinition definition = new AlertManagerDefinition();
        definition.setWorkspaceId(workspaceId);
        definition.setStatus(ACTIVE);
        definition.setEncodedData(encodedData);
        Instant now = Instant.now();
        definition.setCreatedAt(now);
        definition.setModifiedAt(now);
        definition.setCreateClientToken(clientToken);
        definitionStorage.put(key(region, workspaceId), definition);
        LOG.infov("Created the AMP alert manager definition of workspace {0}", workspaceId);
        return definition;
    }

    public AlertManagerDefinition describeAlertManagerDefinition(String region, String workspaceId) {
        describeWorkspace(region, workspaceId);
        return definitionStorage.get(key(region, workspaceId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Alert manager definition not found in workspace " + workspaceId, 404));
    }

    public AlertManagerDefinition putAlertManagerDefinition(String region, String workspaceId, String encodedData) {
        return putAlertManagerDefinition(region, workspaceId, encodedData, null);
    }

    /**
     * Replaces the workspace's alert manager definition. A retry of the put, by its {@code clientToken}, answers what
     * the put answered and changes nothing, so it never undoes a later put; the token reused with another definition
     * is a ConflictException.
     */
    public synchronized AlertManagerDefinition putAlertManagerDefinition(String region, String workspaceId,
                                                                         String encodedData, String clientToken) {
        if (clientToken == null) {
            return replaceAlertManagerDefinition(region, workspaceId, encodedData, null);
        }
        String key = key(region, workspaceId);
        RequestReceipt answer = once(region, workspaceId, PUT_DEFINITION, clientToken, definitionDigest(encodedData),
                () -> definitionReceipt(replaceAlertManagerDefinition(region, workspaceId, encodedData, clientToken)),
                written(() -> definitionStorage.get(key)
                        .filter(changed -> clientToken.equals(changed.getPutClientToken()))
                        .map(ApsService::definitionReceipt)));
        return definitionAnswer(workspaceId, answer);
    }

    private AlertManagerDefinition replaceAlertManagerDefinition(String region, String workspaceId,
                                                                 String encodedData, String clientToken) {
        AlertManagerDefinition definition = describeAlertManagerDefinition(region, workspaceId);
        PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
        String forCortex = definitionForCortex(workspace, encodedData);
        connected().ifPresent(url -> requireAccepted(putDefinition(url, tenant(workspace), forCortex)));
        settlePending(region, workspaceId, PUT_DEFINITION, definition.getPutClientToken(),
                definitionReceipt(definition));
        definition.setEncodedData(encodedData);
        definition.setStatus(ACTIVE);
        definition.setStatusReason(null);
        definition.setModifiedAt(Instant.now());
        definition.setPutClientToken(clientToken);
        definitionStorage.put(key(region, workspaceId), definition);
        return definition;
    }

    public void deleteAlertManagerDefinition(String region, String workspaceId) {
        deleteAlertManagerDefinition(region, workspaceId, null);
    }

    /**
     * Deletes the workspace's alert manager definition. A retry of a delete that succeeded, by its {@code clientToken},
     * answers the same and deletes nothing created since.
     */
    public synchronized void deleteAlertManagerDefinition(String region, String workspaceId, String clientToken) {
        once(region, workspaceId, DELETE_DEFINITION, clientToken, "", () -> {
            removeAlertManagerDefinition(region, workspaceId);
            return new RequestReceipt();
        }, removal(() -> definitionStorage.get(key(region, workspaceId)).map(AlertManagerDefinition::getCreatedAt)));
    }

    private void removeAlertManagerDefinition(String region, String workspaceId) {
        AlertManagerDefinition definition = describeAlertManagerDefinition(region, workspaceId);
        PrometheusWorkspace workspace = describeWorkspace(region, workspaceId);
        if (cortex.isStarted()) {
            String tenant = tenant(workspace);
            try {
                Optional<String> url = connected();
                if (url.isPresent()) {
                    cortex.deleteAlertManagerDefinition(url.get(), tenant);
                } else {
                    // The Cortex that ran it could not be reached: it is deleted the next time Cortex is used.
                    unsettleDefinition(tenant);
                }
            } catch (RuntimeException e) {
                unsettleDefinition(tenant);
                throw e;
            }
        }
        settlePending(region, workspaceId, CREATE_DEFINITION, definition.getCreateClientToken(),
                definitionReceipt(definition));
        settlePending(region, workspaceId, PUT_DEFINITION, definition.getPutClientToken(),
                definitionReceipt(definition));
        definitionStorage.delete(key(region, workspaceId));
        LOG.infov("Deleted the AMP alert manager definition of workspace {0}", workspaceId);
    }

    // ── Workspace configuration ──

    /** The workspace's configuration, AMP's default for each member it never set. */
    public WorkspaceConfiguration describeWorkspaceConfiguration(String region, String workspaceId) {
        describeWorkspace(region, workspaceId);
        WorkspaceConfiguration stored = configurationStorage.get(key(region, workspaceId))
                .orElseGet(WorkspaceConfiguration::new);
        WorkspaceConfiguration effective = new WorkspaceConfiguration();
        effective.setWorkspaceId(workspaceId);
        effective.setLimitsPerLabelSet(stored.getLimitsPerLabelSet() != null ? stored.getLimitsPerLabelSet()
                : List.of());
        effective.setRetentionPeriodInDays(Objects.requireNonNullElse(stored.getRetentionPeriodInDays(),
                CortexLimits.DEFAULT_RETENTION_DAYS));
        effective.setOutOfOrderTimeWindowInSeconds(Objects.requireNonNullElse(
                stored.getOutOfOrderTimeWindowInSeconds(), CortexLimits.DEFAULT_OUT_OF_ORDER_SECONDS));
        effective.setRuleQueryOffsetInSeconds(Objects.requireNonNullElse(stored.getRuleQueryOffsetInSeconds(),
                CortexLimits.DEFAULT_RULE_QUERY_OFFSET_SECONDS));
        return effective;
    }

    public void updateWorkspaceConfiguration(String region, String workspaceId, List<LabelSetLimit> limitsPerLabelSet,
                                             Integer retentionPeriodInDays, Integer outOfOrderTimeWindowInSeconds,
                                             Integer ruleQueryOffsetInSeconds) {
        updateWorkspaceConfiguration(region, workspaceId, limitsPerLabelSet, retentionPeriodInDays,
                outOfOrderTimeWindowInSeconds, ruleQueryOffsetInSeconds, null);
    }

    /**
     * Sets the members given, keeping the others, and has a running Cortex apply them to the workspace's tenant. A
     * Cortex started later is given them when it starts. A retry of the update, by its {@code clientToken}, changes
     * nothing, so it never undoes a later update; the token reused with another request is a ConflictException.
     */
    public synchronized void updateWorkspaceConfiguration(String region, String workspaceId,
                                                          List<LabelSetLimit> limitsPerLabelSet,
                                                          Integer retentionPeriodInDays,
                                                          Integer outOfOrderTimeWindowInSeconds,
                                                          Integer ruleQueryOffsetInSeconds, String clientToken) {
        Map<String, Object> request = new HashMap<>();
        request.put("limitsPerLabelSet", limitsPerLabelSet);
        request.put("retentionPeriodInDays", retentionPeriodInDays);
        request.put("outOfOrderTimeWindowInSeconds", outOfOrderTimeWindowInSeconds);
        request.put("ruleQueryOffsetInSeconds", ruleQueryOffsetInSeconds);
        once(region, workspaceId, UPDATE_CONFIGURATION, clientToken, ApsRequestShapes.fingerprint(request), () -> {
            configure(region, workspaceId, limitsPerLabelSet, retentionPeriodInDays, outOfOrderTimeWindowInSeconds,
                    ruleQueryOffsetInSeconds, clientToken);
            return new RequestReceipt(ACTIVE, null, null);
        }, written(() -> configurationStorage.get(key(region, workspaceId))
                .filter(configuration -> clientToken.equals(configuration.getUpdateClientToken()))
                .map(configuration -> new RequestReceipt(ACTIVE, null, null))));
    }

    private void configure(String region, String workspaceId, List<LabelSetLimit> limitsPerLabelSet,
                           Integer retentionPeriodInDays, Integer outOfOrderTimeWindowInSeconds,
                           Integer ruleQueryOffsetInSeconds, String clientToken) {
        describeWorkspace(region, workspaceId);
        if (limitsPerLabelSet == null && retentionPeriodInDays == null && outOfOrderTimeWindowInSeconds == null
                && ruleQueryOffsetInSeconds == null) {
            // The model's UpdateWorkspaceConfiguration documentation, word for word.
            throw ApsRequestShapes.validation("You must specify at least one of limitsPerLabelSet or"
                    + " retentionPeriodInDays for the request to be valid.", "OTHER");
        }
        if (limitsPerLabelSet != null) {
            requireLabelSets(workspaceId, limitsPerLabelSet);
        }
        if (retentionPeriodInDays != null && (retentionPeriodInDays < 1
                || retentionPeriodInDays > CortexLimits.MAX_RETENTION_DAYS)) {
            throw invalid("retentionPeriodInDays",
                    "retentionPeriodInDays must be between 1 and " + CortexLimits.MAX_RETENTION_DAYS + ".");
        }
        if (outOfOrderTimeWindowInSeconds != null) {
            if (outOfOrderTimeWindowInSeconds < 0) {
                throw invalid("outOfOrderTimeWindowInSeconds", "outOfOrderTimeWindowInSeconds must be at least 0.");
            }
            requireWithinQuota(CortexLimits.OUT_OF_ORDER_WINDOW, outOfOrderTimeWindowInSeconds, workspaceId,
                    "outOfOrderTimeWindowInSeconds");
        }
        if (ruleQueryOffsetInSeconds != null && (ruleQueryOffsetInSeconds < 0
                || ruleQueryOffsetInSeconds > CortexLimits.MAX_RULE_QUERY_OFFSET_SECONDS)) {
            throw invalid("ruleQueryOffsetInSeconds", "ruleQueryOffsetInSeconds must be between 0 and "
                    + CortexLimits.MAX_RULE_QUERY_OFFSET_SECONDS + ".");
        }
        String key = key(region, workspaceId);
        Optional<WorkspaceConfiguration> previous = configurationStorage.get(key);
        WorkspaceConfiguration before = previous.orElseGet(WorkspaceConfiguration::new);
        WorkspaceConfiguration configuration = new WorkspaceConfiguration();
        configuration.setWorkspaceId(workspaceId);
        // Built anew, so the stored configuration is left as it was until the new one is stored.
        configuration.setLimitsPerLabelSet(limitsPerLabelSet != null ? limitsPerLabelSet
                : before.getLimitsPerLabelSet());
        configuration.setRetentionPeriodInDays(retentionPeriodInDays != null ? retentionPeriodInDays
                : before.getRetentionPeriodInDays());
        configuration.setOutOfOrderTimeWindowInSeconds(outOfOrderTimeWindowInSeconds != null
                ? outOfOrderTimeWindowInSeconds : before.getOutOfOrderTimeWindowInSeconds());
        configuration.setRuleQueryOffsetInSeconds(ruleQueryOffsetInSeconds != null ? ruleQueryOffsetInSeconds
                : before.getRuleQueryOffsetInSeconds());
        configuration.setUpdateClientToken(clientToken);
        settlePending(region, workspaceId, UPDATE_CONFIGURATION, before.getUpdateClientToken(),
                new RequestReceipt(ACTIVE, null, null));
        configurationStorage.put(key, configuration);
        if (cortex.isStarted()) {
            try {
                connected().ifPresent(url -> writeRuntimeConfig());
            } catch (RuntimeException e) {
                // Cortex kept the limits it had, so the workspace keeps its configuration too, which the next use of
                // Cortex gives it again.
                previous.ifPresentOrElse(kept -> configurationStorage.put(key, kept),
                        () -> configurationStorage.delete(key));
                synced = -1;
                throw e;
            }
        }
    }

    private void requireLabelSets(String workspaceId, List<LabelSetLimit> limitsPerLabelSet) {
        requireWithinQuota(CortexLimits.LABEL_SET_LIMITS, limitsPerLabelSet.size(), workspaceId, "limitsPerLabelSet");
        Set<Map<String, String>> seen = new HashSet<>();
        for (LabelSetLimit limit : limitsPerLabelSet) {
            if (limit == null || limit.getLabelSet() == null) {
                throw invalid("limitsPerLabelSet", "Each entry of limitsPerLabelSet must have limits and a labelSet.");
            }
            if (limit.getMaxSeries() != null && limit.getMaxSeries() < 0) {
                throw invalid("limitsPerLabelSet.limits.maxSeries", "maxSeries must be at least 0.");
            }
            for (Map.Entry<String, String> label : limit.getLabelSet().entrySet()) {
                requireLabel(label.getKey(), label.getValue());
            }
            if (!seen.add(limit.getLabelSet())) {
                throw invalid(LABEL_SET, "A label set is a unique combination of label-value pairs, and "
                        + limit.getLabelSet() + " is given more than once.");
            }
        }
    }

    /** A label as the model's LabelSet documents it. */
    private static void requireLabel(String name, String value) {
        if (name == null || !LABEL_NAME.matcher(name).matches()) {
            throw invalid(LABEL_SET, "Label name " + name + " must match " + LABEL_NAME.pattern() + ".");
        }
        if (value == null || value.isBlank() || value.chars().anyMatch(c -> c < 0x20 || c > 0x7e)) {
            throw invalid(LABEL_SET, "The value of label " + name + " must be ASCII characters, not control"
                    + " characters, with at least one that is not whitespace.");
        }
        if ("__name__".equals(name) && !METRIC_NAME.matcher(value).matches()) {
            throw invalid(LABEL_SET, "The metric name " + value + " must match " + METRIC_NAME.pattern() + ".");
        }
    }

    // ── Logging configurations ──

    /**
     * Has the workspace's ruler and Alertmanager warnings and errors go to {@code logGroupArn}: ACTIVE when the calling
     * account has the log group, which AWS requires to exist beforehand, and CREATION_FAILED with the reason otherwise.
     * A retry of the request that created the configuration answers it; any other create of a second one is a
     * ValidationException, as CreateLoggingConfiguration models no ConflictException (AWS documents neither case).
     */
    public synchronized LoggingConfiguration createLoggingConfiguration(String region, String workspaceId,
                                                                        String logGroupArn, String clientToken) {
        LoggingConfiguration configuration = new LoggingConfiguration();
        configuration.setLogGroupArn(logGroupArn);
        return createConfiguration(logging.logging(), region, workspaceId, configuration, clientToken,
                "logging configuration");
    }

    public LoggingConfiguration describeLoggingConfiguration(String region, String workspaceId) {
        return describeConfiguration(logging.logging(), region, workspaceId, "Logging configuration");
    }

    /**
     * Has the workspace's events go to {@code logGroupArn} instead: ACTIVE when the calling account has the log group,
     * UPDATE_FAILED with the reason otherwise. Events go out only while a configuration is ACTIVE. A retry, by its
     * {@code clientToken}, answers what the update did and changes nothing, so it never undoes a later update.
     */
    public synchronized RequestReceipt updateLoggingConfiguration(String region, String workspaceId,
                                                                  String logGroupArn, String clientToken) {
        return once(region, workspaceId, UPDATE_LOGGING, clientToken, logGroupArn, () -> {
            LoggingConfiguration updated = new LoggingConfiguration();
            updated.setLogGroupArn(logGroupArn);
            return updateConfiguration(logging.logging(), region,
                    describeLoggingConfiguration(region, workspaceId), updated);
        });
    }

    /**
     * Deletes the configuration; a retry of a delete that succeeded, by its {@code clientToken}, answers the same and
     * deletes nothing made since.
     */
    public synchronized void deleteLoggingConfiguration(String region, String workspaceId, String clientToken) {
        once(region, workspaceId, DELETE_LOGGING, clientToken, "", () -> {
            describeLoggingConfiguration(region, workspaceId);
            logging.logging().delete(key(region, workspaceId));
            LOG.infov("Deleted the AMP logging configuration of workspace {0}", workspaceId);
            return new RequestReceipt();
        });
    }

    // ── Query logging configurations ──

    /**
     * Has the workspace's queries that process more than {@code qspThreshold} samples go to {@code logGroupArn}, the
     * one destination the model allows, with the statuses and the second create {@link #createLoggingConfiguration}
     * gives.
     */
    public synchronized QueryLoggingConfiguration createQueryLoggingConfiguration(String region, String workspaceId,
                                                                                  String logGroupArn,
                                                                                  long qspThreshold,
                                                                                  String clientToken) {
        QueryLoggingConfiguration configuration = new QueryLoggingConfiguration();
        configuration.setLogGroupArn(logGroupArn);
        configuration.setQspThreshold(qspThreshold);
        return createConfiguration(logging.queryLogging(), region, workspaceId, configuration, clientToken,
                "query logging configuration");
    }

    public QueryLoggingConfiguration describeQueryLoggingConfiguration(String region, String workspaceId) {
        return describeConfiguration(logging.queryLogging(), region, workspaceId, "Query logging configuration");
    }

    /** As {@link #updateLoggingConfiguration}, for the query logging configuration's destination and threshold. */
    public synchronized RequestReceipt updateQueryLoggingConfiguration(String region, String workspaceId,
                                                                       String logGroupArn, long qspThreshold,
                                                                       String clientToken) {
        return once(region, workspaceId, UPDATE_QUERY_LOGGING, clientToken, logGroupArn + "\n" + qspThreshold, () -> {
            QueryLoggingConfiguration updated = new QueryLoggingConfiguration();
            updated.setLogGroupArn(logGroupArn);
            updated.setQspThreshold(qspThreshold);
            return updateConfiguration(logging.queryLogging(), region,
                    describeQueryLoggingConfiguration(region, workspaceId), updated);
        });
    }

    /** As {@link #deleteLoggingConfiguration}, for the query logging configuration. */
    public synchronized void deleteQueryLoggingConfiguration(String region, String workspaceId, String clientToken) {
        once(region, workspaceId, DELETE_QUERY_LOGGING, clientToken, "", () -> {
            describeQueryLoggingConfiguration(region, workspaceId);
            logging.queryLogging().delete(key(region, workspaceId));
            LOG.infov("Deleted the AMP query logging configuration of workspace {0}", workspaceId);
            return new RequestReceipt();
        });
    }

    private <T extends LoggingConfiguration> T createConfiguration(StorageBackend<String, T> store, String region,
                                                                   String workspaceId, T configuration,
                                                                   String clientToken, String kind) {
        describeWorkspace(region, workspaceId);
        String key = key(region, workspaceId);
        Optional<T> existing = store.get(key);
        if (existing.isPresent()) {
            if (clientToken != null && clientToken.equals(existing.get().getClientToken())) {
                return existing.get();
            }
            throw ApsRequestShapes.validation("A " + kind + " already exists for workspace " + workspaceId + ".",
                    "OTHER");
        }
        configuration.setWorkspaceId(workspaceId);
        configuration.setClientToken(clientToken);
        settle(configuration, CREATION_FAILED);
        Instant now = Instant.now();
        configuration.setCreatedAt(now);
        configuration.setModifiedAt(now);
        store.put(key, configuration);
        LOG.infov("Created the AMP {0} of workspace {1}", kind, workspaceId);
        return configuration;
    }

    private <T extends LoggingConfiguration> T describeConfiguration(StorageBackend<String, T> store, String region,
                                                                     String workspaceId, String kind) {
        describeWorkspace(region, workspaceId);
        return store.get(key(region, workspaceId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        kind + " not found in workspace " + workspaceId, 404));
    }

    /**
     * Stores {@code updated}, the new destination of {@code current}, settled, in one write: the stored configuration
     * is never changed, so {@link CortexLogShipper}, which reads it without this service's lock, never sends to a
     * destination still being checked.
     */
    private <T extends LoggingConfiguration> RequestReceipt updateConfiguration(StorageBackend<String, T> store,
                                                                                String region, T current, T updated) {
        updated.setWorkspaceId(current.getWorkspaceId());
        updated.setClientToken(current.getClientToken());
        updated.setCreatedAt(current.getCreatedAt());
        settle(updated, UPDATE_FAILED);
        updated.setModifiedAt(Instant.now());
        store.put(key(region, current.getWorkspaceId()), updated);
        return new RequestReceipt(updated.getStatus(), updated.getStatusReason(), null);
    }

    /**
     * ACTIVE when the calling account has the log group the configuration names, {@code failed} with the reason
     * otherwise. A log group of another account, or of a Region outside the ARN's partition, is not one the account
     * has.
     */
    private void settle(LoggingConfiguration configuration, String failed) {
        Optional<String> missing = missingLogGroup(configuration.getLogGroupArn(), regionResolver, logGroups);
        configuration.setStatus(missing.isEmpty() ? ACTIVE : failed);
        configuration.setStatusReason(missing.orElse(null));
    }

    /**
     * Why the calling account cannot send to the log group {@code logGroupArn} names, empty when it has the log group,
     * which {@code logGroups} tells by name and Region. A log group of another account, or of a Region outside the
     * ARN's partition, is not one the account has. Workspaces and scrapers settle their logging configurations by it.
     */
    static Optional<String> missingLogGroup(String logGroupArn, RegionResolver regionResolver,
                                            BiPredicate<String, String> logGroups) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(logGroupArn);
        String name = logGroupName(arn);
        boolean exists = arn.partition().equals(regionResolver.partitionForRegion(arn.region()))
                && arn.accountId().equals(regionResolver.getAccountId())
                && logGroups.test(name, arn.region());
        return exists ? Optional.empty() : Optional.of(CloudWatchLogsService.missingLogGroupReason(name));
    }

    /** The log group name of a log group ARN of the model's pattern, {@code ...:log-group:<name>:*}. */
    static String logGroupName(AwsArnUtils.Arn arn) {
        String resource = arn.resource();
        return resource.substring("log-group:".length(), resource.length() - ":*".length());
    }

    /**
     * Runs {@code act}, the workspace's {@code operation} asking {@code request}, and keeps what it answered under
     * {@code clientToken}; a request whose token the workspace's {@code operation} already took answers that instead,
     * and changes nothing. A retry, however late, then never undoes a request made after the one it repeats. The same
     * token with another request is a ConflictException. Receipts are kept until the workspace is deleted.
     */
    private RequestReceipt once(String region, String workspaceId, String operation, String clientToken,
                                String request, Supplier<RequestReceipt> act) {
        return once(region, workspaceId, operation, clientToken, request, act, null);
    }

    /** As above, kept pending while it runs, with {@code recovery} telling a retry of it interrupted what it did. */
    private RequestReceipt once(String region, String workspaceId, String operation, String clientToken,
                                String request, Supplier<RequestReceipt> act, Recovery recovery) {
        if (clientToken == null) {
            return act.get();
        }
        ApsRequestShapes.checkClientToken(operation, clientToken);
        describeWorkspace(region, workspaceId);
        return once(receiptKey(region, workspaceId, operation, clientToken), request, act, recovery);
    }

    private static String receiptKey(String region, String workspaceId, String operation, String clientToken) {
        return key(region, workspaceId) + "::" + operation + "::" + clientToken;
    }

    /**
     * Completes, with {@code answer}, the receipt of the request {@code clientToken} made as {@code operation} if it is
     * still pending: what that request did is about to be changed or removed, so its retry answers it from then on
     * rather than making it again.
     */
    private void settlePending(String region, String workspaceId, String operation, String clientToken,
                               RequestReceipt answer) {
        if (clientToken == null) {
            return;
        }
        String receiptKey = receiptKey(region, workspaceId, operation, clientToken);
        receipts.get(receiptKey).filter(RequestReceipt::isPending).ifPresent(pending -> {
            answer.setRequest(pending.getRequest());
            receipts.put(receiptKey, answer);
        });
    }

    /**
     * As above, with the receipt kept under {@code receiptKey}. With a {@code recovery}, the receipt is kept pending
     * before {@code act} runs, with the mark {@code recovery} gives, and completed with what it answered after: a stop
     * or a failed write between the change and its receipt leaves the pending one, persistent and WAL storage writing
     * each change in turn. A retry of it answers what {@code recovery} tells the request did, and runs it again only
     * where it tells it never ran, so a retry neither repeats a change nor undoes a later request. A refusal changes
     * nothing, and the token is free again.
     */
    private RequestReceipt once(String receiptKey, String request, Supplier<RequestReceipt> act, Recovery recovery) {
        Optional<RequestReceipt> receipt = receipts.get(receiptKey);
        if (receipt.isPresent() && !request.equals(receipt.get().getRequest())) {
            throw new AwsException("ConflictException",
                    "clientToken has already been used with a different request.", 409);
        }
        if (receipt.isPresent() && !receipt.get().isPending()) {
            return receipt.get();
        }
        RequestReceipt answered = receipt.isPresent() && recovery != null
                ? recovery.settled().apply(receipt.get().getMark()) : null;
        if (answered == null) {
            if (recovery != null) {
                RequestReceipt pending = new RequestReceipt();
                pending.setRequest(request);
                pending.setPending(true);
                pending.setMark(recovery.mark().get());
                receipts.put(receiptKey, pending);
            }
            try {
                answered = act.get();
            } catch (AwsException refused) {
                if (recovery != null) {
                    receipts.delete(receiptKey);
                }
                throw refused;
            }
        }
        answered.setRequest(request);
        receipts.put(receiptKey, answered);
        return answered;
    }

    /**
     * How a retry of an interrupted request tells what it did. {@code mark} gives what the request needs kept of its
     * resource as it is before it runs, null for none, kept in the pending receipt. {@code settled} gives, from that
     * mark and the resource as it is now, the answer of a request that ran, or null for one that never ran, to run
     * again.
     */
    private record Recovery(Supplier<String> mark, Function<String, RequestReceipt> settled) { }

    /**
     * The recovery of a delete of the resource {@code createdAt} gives the time of: done once the resource it found is
     * gone, or made again since, so its retry never deletes a resource made after it.
     */
    private static Recovery removal(Supplier<Optional<Instant>> createdAt) {
        Supplier<String> mark = () -> createdAt.get().map(Instant::toString).orElse(null);
        return new Recovery(mark,
                before -> before != null && !before.equals(mark.get()) ? new RequestReceipt() : null);
    }

    /**
     * The recovery of a create, put or update whose resource keeps the clientToken of the request that last wrote it:
     * {@code answerIfWritten} gives the answer while the resource still keeps the retried request's token, so it ran.
     * Otherwise it never ran, as a later write completes the pending receipt of the one it replaces before it writes,
     * and it runs again.
     */
    private static Recovery written(Supplier<Optional<RequestReceipt>> answerIfWritten) {
        return new Recovery(() -> null, before -> answerIfWritten.get().orElse(null));
    }

    /**
     * A request that carries a rules file or an alert manager definition, by a digest of its members, so its receipt
     * keeps no second copy of the file.
     */
    private static String digest(Map<String, Object> request) {
        return Digests.sha256Hex(ApsRequestShapes.fingerprint(request));
    }

    private static String definitionDigest(String encodedData) {
        Map<String, Object> request = new HashMap<>();
        request.put("data", encodedData);
        return digest(request);
    }

    private String namespaceArn(String region, String workspaceId, String name) {
        return regionResolver.buildArn("aps", region, NAMESPACE_PREFIX + workspaceId + "/" + name);
    }

    private static RequestReceipt namespaceReceipt(RuleGroupsNamespace namespace) {
        RequestReceipt receipt = new RequestReceipt(namespace.getStatus(), namespace.getStatusReason(), null);
        receipt.setTags(namespace.getTags() == null ? null : new HashMap<>(namespace.getTags()));
        return receipt;
    }

    /** What a create or put of the namespace answered, from its receipt. */
    private RuleGroupsNamespace namespaceAnswer(String region, String workspaceId, String name,
                                                RequestReceipt receipt) {
        RuleGroupsNamespace answer = new RuleGroupsNamespace();
        answer.setName(name);
        answer.setWorkspaceId(workspaceId);
        answer.setArn(namespaceArn(region, workspaceId, name));
        answer.setStatus(receipt.getStatus());
        answer.setStatusReason(receipt.getStatusReason());
        answer.setTags(receipt.getTags());
        return answer;
    }

    private static RequestReceipt definitionReceipt(AlertManagerDefinition definition) {
        return new RequestReceipt(definition.getStatus(), definition.getStatusReason(), null);
    }

    /** What a create or put of the definition answered, from its receipt. */
    private static AlertManagerDefinition definitionAnswer(String workspaceId, RequestReceipt receipt) {
        AlertManagerDefinition answer = new AlertManagerDefinition();
        answer.setWorkspaceId(workspaceId);
        answer.setStatus(receipt.getStatus());
        answer.setStatusReason(receipt.getStatusReason());
        return answer;
    }

    // ── Resource policy ──

    /**
     * Attaches {@code policyDocument}, a JSON object, to the workspace under a new revision. A retry of a put, by its
     * {@code clientToken}, answers the revision that put made and changes nothing; the token reused with another
     * document is a ConflictException. A {@code revisionId} that is not the current one's, or {@code NO_POLICY} when
     * the workspace has one, is a ConflictException; without one, the policy is replaced whatever its revision. The
     * policy is stored as given.
     */
    public synchronized RequestReceipt putResourcePolicy(String region, String workspaceId, String policyDocument,
                                                         String revisionId, String clientToken) {
        describeWorkspace(region, workspaceId);
        if (!JsonDocuments.isObject(policyDocument)) {
            throw invalid("policyDocument", "The policy document must be a JSON object.");
        }
        return once(region, workspaceId, PUT_POLICY, clientToken, policyDocument, () -> {
            String key = key(region, workspaceId);
            if (revisionId != null) {
                requireRevision(workspaceId, policyStorage.get(key).map(WorkspacePolicy::getRevisionId)
                        .orElse(NO_POLICY), revisionId);
            }
            WorkspacePolicy policy = new WorkspacePolicy();
            policy.setWorkspaceId(workspaceId);
            policy.setPolicyDocument(policyDocument);
            policy.setPolicyPrincipalIds(iamService == null ? null : iamService.keptPolicyPrincipals(policyDocument));
            policy.setRevisionId(UUID.randomUUID().toString());
            policy.setStatus(ACTIVE);
            policyStorage.put(key, policy);
            LOG.infov("Put the AMP resource policy of workspace {0}", workspaceId);
            return new RequestReceipt(policy.getStatus(), null, policy.getRevisionId());
        });
    }

    /** Package-private for tests: the IAM that keeps the principals a workspace policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * The document of {@code policy} as it is shown and decided, by the ids it keeps: a role or user deleted since by
     * its unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    public String policyAsKept(WorkspacePolicy policy) {
        return iamService == null || policy.getPolicyDocument() == null ? policy.getPolicyDocument()
                : iamService.resourcePolicyAsKept(policy.getPolicyDocument(), policy.getPolicyPrincipalIds());
    }

    public WorkspacePolicy describeResourcePolicy(String region, String workspaceId) {
        describeWorkspace(region, workspaceId);
        return policyStorage.get(key(region, workspaceId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource policy not found for workspace " + workspaceId, 404));
    }

    /**
     * Deletes the workspace's resource policy; a {@code revisionId} other than the current one's is a conflict. A retry
     * of a delete that succeeded, by its {@code clientToken}, answers the same and deletes nothing put since.
     */
    public synchronized void deleteResourcePolicy(String region, String workspaceId, String revisionId,
                                                  String clientToken) {
        once(region, workspaceId, DELETE_POLICY, clientToken, "", () -> {
            WorkspacePolicy policy = describeResourcePolicy(region, workspaceId);
            if (revisionId != null) {
                requireRevision(workspaceId, policy.getRevisionId(), revisionId);
            }
            policyStorage.delete(key(region, workspaceId));
            LOG.infov("Deleted the AMP resource policy of workspace {0}", workspaceId);
            return new RequestReceipt();
        });
    }

    private static void requireRevision(String workspaceId, String current, String given) {
        if (!current.equals(given)) {
            throw new AwsException("ConflictException", "The revision ID " + given
                    + " is not the current revision of the resource policy of workspace " + workspaceId + ".", 409);
        }
    }

    // ── Cortex ──

    /**
     * The base URL of a ready Cortex that holds everything stored, for the data plane, starting it if need be: one
     * not yet handed everything, a replacement included, is handed it first, under the lock. Taken without the lock
     * when the ready Cortex already holds it. Throws when no Cortex can be started, and while Cortex still holds a
     * change it failed to settle, which it would otherwise serve and evaluate.
     */
    public String syncedCortex() {
        CortexSidecarManager.Ready ready = cortex.require();
        if (ready.generation() == synced) {
            return ready.url();
        }
        synchronized (this) {
            CortexSidecarManager.Ready current = cortex.require();
            sync(current);
            if (synced != current.generation()) {
                throw new AwsException("InternalServerException", "Cortex could not be given every workspace's rule"
                        + " groups and alert manager definition as stored", 500);
            }
            return current.url();
        }
    }

    /**
     * A ready Cortex, starting it if need be, that holds everything stored; empty when none can be started, and then
     * the next Cortex used is handed everything again.
     */
    private Optional<String> connected() {
        Optional<CortexSidecarManager.Ready> ready = cortex.ready();
        if (ready.isEmpty()) {
            synced = -1;
            return Optional.empty();
        }
        sync(ready.get());
        return Optional.of(ready.get().url());
    }

    /** Hands the Cortex everything stored, unless it was the last one handed everything. */
    private void sync(CortexSidecarManager.Ready ready) {
        if (synced != ready.generation()) {
            reconcile(ready.url());
            // A change Cortex failed while being handed everything is settled the next time.
            synced = unsettledNamespaces.isEmpty() && unsettledDefinitions.isEmpty() ? ready.generation() : -1;
        }
    }

    /**
     * Hands Cortex everything stored and settles what it failed a change of. Until it has, what is unsettled stays so.
     */
    private void reconcile(String url) {
        Set<TenantNamespace> namespaces = Set.copyOf(unsettledNamespaces);
        Set<String> definitions = Set.copyOf(unsettledDefinitions);
        unsettledNamespaces.clear();
        unsettledDefinitions.clear();
        try {
            handOver(url, namespaces, definitions);
        } catch (RuntimeException e) {
            unsettledNamespaces.addAll(namespaces);
            unsettledDefinitions.addAll(definitions);
            throw e;
        }
    }

    /**
     * Hands Cortex every account's namespaces, alert manager definitions and configurations. A namespace or definition
     * Cortex refuses, stored while none ran, is marked failed with Cortex's reason and deleted from Cortex, which would
     * otherwise run what it held before, or part of a namespace; one it takes is active. An unsettled namespace or
     * definition stored nowhere is deleted from Cortex.
     */
    private void handOver(String url, Set<TenantNamespace> unsettled, Set<String> unsettledTenants) {
        Set<TenantNamespace> stored = new HashSet<>();
        Set<String> storedDefinitions = new HashSet<>();
        String defaultAccount = regionResolver.getDefaultAccountId();
        for (AccountEntry<RuleGroupsNamespace> entry : AccountAwareStorageBackend.entriesOnceInEveryAccount(
                namespaceStorage, defaultAccount, k -> true)) {
            RuleGroupsNamespace namespace = entry.value();
            String tenant = tenant(entry.accountId(), namespace.getWorkspaceId());
            stored.add(new TenantNamespace(tenant, namespace.getName()));
            String refusal;
            try {
                refusal = pushNamespace(url, tenant, namespace.getName(), rulesFile(namespace.getEncodedData()),
                        ApsRulesFile.NONE);
            } catch (AwsException e) {
                if (!"ValidationException".equals(e.getErrorCode())) {
                    throw e;
                }
                refusal = e.getMessage();
            }
            if (refusal != null) {
                cortex.deleteNamespace(url, tenant, namespace.getName());
            }
            if (recordOutcome(namespace.getStatus(), namespace.getStatusReason(), refusal,
                    namespace.getCreatedAt(), namespace.getModifiedAt(), namespace::setStatus,
                    namespace::setStatusReason)) {
                AccountAwareStorageBackend.putInAccount(namespaceStorage, entry.accountId(), entry.key(), namespace);
            }
        }
        for (AccountEntry<AlertManagerDefinition> entry : AccountAwareStorageBackend.entriesOnceInEveryAccount(
                definitionStorage, defaultAccount, k -> true)) {
            AlertManagerDefinition definition = entry.value();
            String tenant = tenant(entry.accountId(), definition.getWorkspaceId());
            storedDefinitions.add(tenant);
            String refusal;
            try {
                refusal = cortex.putAlertManagerDefinition(url, tenant,
                        ApsAlertManagerDefinitionFile.forCortex(decode(definition.getEncodedData()),
                                flociEndpoint.get(), workspaceKey(entry.accountId(), entry.key())));
            } catch (AwsException e) {
                if (!"ValidationException".equals(e.getErrorCode())) {
                    throw e;
                }
                refusal = e.getMessage();
            }
            if (refusal != null) {
                cortex.deleteAlertManagerDefinition(url, tenant);
            }
            if (recordOutcome(definition.getStatus(), definition.getStatusReason(), refusal,
                    definition.getCreatedAt(), definition.getModifiedAt(), definition::setStatus,
                    definition::setStatusReason)) {
                AccountAwareStorageBackend.putInAccount(definitionStorage, entry.accountId(), entry.key(), definition);
            }
        }
        for (TenantNamespace namespace : unsettled) {
            if (!stored.contains(namespace)) {
                cortex.deleteNamespace(url, namespace.tenant(), namespace.name());
            }
        }
        for (String tenant : unsettledTenants) {
            if (!storedDefinitions.contains(tenant)) {
                cortex.deleteAlertManagerDefinition(url, tenant);
            }
        }
        if (cortex.keepsData()) {
            deleteUnstored(url, stored, storedDefinitions);
        }
        writeRuntimeConfig();
        LOG.infov("Handed Cortex at {0} every AMP workspace''s rule groups, alert manager definition and configuration",
                url);
    }

    /**
     * Has a Cortex that keeps what it holds delete what it holds that is stored nowhere, as what was deleted while no
     * Cortex ran, or before a restart, is: the tenants of deleted workspaces whole, samples included, the namespaces
     * {@code stored} does not name, and the alert manager definitions of the tenants {@code storedDefinitions} does
     * not name. Cortex lists every tenant's namespaces and definitions; the tenants it holds only samples of are those
     * still to delete. One it fails to delete stays to be, by the next Cortex handed everything; until then its
     * namespaces and definition, which Cortex would go on evaluating and sending, are unsettled, as a deleted
     * workspace's are, and deleted one by one. Its samples, which no workspace reaches, hold up nothing.
     */
    private void deleteUnstored(String url, Set<TenantNamespace> stored, Set<String> storedDefinitions) {
        String defaultAccount = regionResolver.getDefaultAccountId();
        Set<String> workspaces = workspacesByTenant().keySet();
        Map<String, Set<String>> namespaces = cortex.ruleNamespaces(url);
        Set<String> definitions = cortex.alertManagerTenants(url);
        Set<String> retired = new HashSet<>();
        for (String tenant : namespaces.keySet()) {
            if (!workspaces.contains(tenant)) {
                retired.add(tenant);
            }
        }
        for (String tenant : definitions) {
            if (!workspaces.contains(tenant)) {
                retired.add(tenant);
            }
        }
        List<AccountEntry<String>> recorded = tenantsToDelete();
        Set<String> toDelete = new HashSet<>();
        for (AccountEntry<String> entry : recorded) {
            if (workspaces.contains(entry.value())) {
                // A delete Floci stopped in before the workspace went: the workspace is still stored, and kept whole.
                AccountAwareStorageBackend.deleteInAccount(tenantsToDelete, entry.accountId(), entry.key());
            } else {
                toDelete.add(entry.value());
            }
        }
        retired.addAll(toDelete);
        Set<String> deleted = new HashSet<>();
        for (String tenant : retired) {
            if (cortex.deleteTenant(url, tenant)) {
                deleted.add(tenant);
                continue;
            }
            if (!toDelete.contains(tenant)) {
                AccountAwareStorageBackend.putInAccount(tenantsToDelete, defaultAccount, tenant, tenant);
            }
            for (String name : namespaces.getOrDefault(tenant, Set.of())) {
                unsettle(new TenantNamespace(tenant, name));
            }
            if (definitions.contains(tenant)) {
                unsettleDefinition(tenant);
            }
        }
        for (AccountEntry<String> entry : recorded) {
            if (deleted.contains(entry.value())) {
                AccountAwareStorageBackend.deleteInAccount(tenantsToDelete, entry.accountId(), entry.key());
            }
        }
        for (Map.Entry<String, Set<String>> tenant : namespaces.entrySet()) {
            if (workspaces.contains(tenant.getKey())) {
                for (String name : tenant.getValue()) {
                    if (!stored.contains(new TenantNamespace(tenant.getKey(), name))) {
                        cortex.deleteNamespace(url, tenant.getKey(), name);
                    }
                }
            }
        }
        for (String tenant : definitions) {
            if (workspaces.contains(tenant) && !storedDefinitions.contains(tenant)) {
                cortex.deleteAlertManagerDefinition(url, tenant);
            }
        }
    }

    /** The tenants still to delete, in every account. */
    private List<AccountEntry<String>> tenantsToDelete() {
        return AccountAwareStorageBackend.entriesOnceInEveryAccount(tenantsToDelete,
                regionResolver.getDefaultAccountId(), k -> true);
    }

    /**
     * Sets the status Cortex's answer gives something stored: active when taken, and when refused, failed as it was
     * last written, created or updated. Whether the status changed.
     */
    private static boolean recordOutcome(String status, String reason, String refusal, Instant createdAt,
                                         Instant modifiedAt, Consumer<String> setStatus, Consumer<String> setReason) {
        String outcome = refusal == null ? ACTIVE
                : Objects.equals(createdAt, modifiedAt) ? "CREATION_FAILED" : "UPDATE_FAILED";
        if (outcome.equals(status) && Objects.equals(refusal, reason)) {
            return false;
        }
        setStatus.accept(outcome);
        setReason.accept(refusal);
        return true;
    }

    /** Gives the managed Cortex every account's workspace configurations, by tenant. */
    private void writeRuntimeConfig() {
        Map<String, WorkspaceConfiguration> configurations = new LinkedHashMap<>();
        for (AccountEntry<WorkspaceConfiguration> entry : AccountAwareStorageBackend.entriesOnceInEveryAccount(
                configurationStorage, regionResolver.getDefaultAccountId(), k -> true)) {
            configurations.put(tenant(entry.accountId(), entry.value().getWorkspaceId()), entry.value());
        }
        try {
            if (!cortex.writeRuntimeConfig(CortexRuntimeConfig.render(configurations))) {
                LOG.debug("Cortex was not started by Floci, so it keeps its own runtime configuration");
            }
        } catch (RuntimeException e) {
            throw new AwsException("InternalServerException",
                    "Cortex could not be given the workspace configurations: " + e.getMessage(), 500);
        }
    }

    /**
     * Has Cortex hold the namespace's groups and no other; the reason Cortex refused one, or null. When Cortex refuses
     * a group, or fails part way, it is given back the file it held before.
     */
    private String pushNamespace(String url, String tenant, String name, ApsRulesFile file, ApsRulesFile previous) {
        List<String> sent = new ArrayList<>();
        try {
            List<String> held = cortex.ruleGroupNames(url, tenant, name);
            for (ApsRulesFile.Group group : file.groups()) {
                // Counted before Cortex answers: one that times out may still have stored the group.
                sent.add(group.name());
                String refusal = cortex.putRuleGroup(url, tenant, name, group.yaml());
                if (refusal != null) {
                    // Cortex keeps nothing of a group it refuses.
                    sent.remove(sent.size() - 1);
                    restore(url, tenant, name, sent, previous);
                    // Cortex answers a rule whose expression it cannot parse with no reason.
                    return refusal.isEmpty() ? ApsRulesFile.MALFORMED : refusal;
                }
            }
            for (String group : held) {
                if (!sent.contains(group)) {
                    cortex.deleteRuleGroup(url, tenant, name, group);
                }
            }
            return null;
        } catch (RuntimeException e) {
            restore(url, tenant, name, sent, previous);
            throw e;
        }
    }

    /**
     * Gives Cortex back the namespace's previous file after part of a new one: its groups put back, and the new file's
     * other groups it was sent deleted. When Cortex fails that too, the namespace is settled the next time Cortex is
     * used.
     */
    private void restore(String url, String tenant, String name, List<String> sent, ApsRulesFile previous) {
        try {
            for (ApsRulesFile.Group group : previous.groups()) {
                cortex.putRuleGroup(url, tenant, name, group.yaml());
            }
            for (String group : sent) {
                if (previous.groups().stream().noneMatch(before -> group.equals(before.name()))) {
                    cortex.deleteRuleGroup(url, tenant, name, group);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv("Cortex was not given back rule groups namespace {0} of tenant {1}, so it is the next time"
                    + " Cortex is used: {2}", name, tenant, e.getMessage());
            unsettle(new TenantNamespace(tenant, name));
        }
    }

    /** Gives Cortex the tenant's alert manager definition; the reason Cortex refused it, or null. */
    private String putDefinition(String url, String tenant, String definition) {
        try {
            return cortex.putAlertManagerDefinition(url, tenant, definition);
        } catch (RuntimeException e) {
            unsettleDefinition(tenant);
            throw e;
        }
    }

    /** Has the next use of Cortex hand it the namespace as stored, or delete it when it is stored nowhere. */
    private void unsettle(TenantNamespace namespace) {
        unsettledNamespaces.add(namespace);
        synced = -1;
    }

    /** Has the next use of Cortex hand it the tenant's alert manager definition as stored, or delete it. */
    private void unsettleDefinition(String tenant) {
        unsettledDefinitions.add(tenant);
        synced = -1;
    }

    private static void requireAccepted(String refusal) {
        if (refusal != null) {
            throw invalid("data", refusal);
        }
    }

    private String definitionForCortex(PrometheusWorkspace workspace, String encodedData) {
        if (encodedData == null || encodedData.isEmpty()) {
            throw invalid("data", "data must not be empty.");
        }
        byte[] file = decode(encodedData);
        ApsAlertManagerDefinitionFile.Size size = ApsAlertManagerDefinitionFile.size(file,
                ApsQuotas.table().value(CortexLimits.ROUTE_NODES));
        requireWithinQuota(CortexLimits.INHIBITION_RULES, size.inhibitionRules(), workspace.getWorkspaceId(), "data");
        requireWithinQuota(CortexLimits.ROUTE_NODES, size.routeNodes(), workspace.getWorkspaceId(), "data");
        return ApsAlertManagerDefinitionFile.forCortex(file, flociEndpoint.get(), workspaceKey(workspace));
    }

    /** The key standing for AMP acting for {@code workspace}, which its Alertmanager signs SNS publishes with. */
    private ServicePrincipalKeys.Key workspaceKey(PrometheusWorkspace workspace) {
        return servicePrincipalKeys.issue("aps", workspace.getArn(), AwsArnUtils.parse(workspace.getArn()).accountId());
    }

    /**
     * As the one above, for the workspace a definition is stored under {@code key} for in {@code accountId}: the
     * workspace's own key, {@code <region>::<workspaceId>} (see {@link #key}).
     */
    private ServicePrincipalKeys.Key workspaceKey(String accountId, String key) {
        String[] parts = key.split("::", 2);
        return servicePrincipalKeys.issue("aps",
                regionResolver.buildArn("aps", parts[0], accountId, WORKSPACE_PREFIX + parts[1]), accountId);
    }

    /** The namespace's rules file, checked as AMP checks it before Cortex reads it. */
    private static ApsRulesFile rulesFile(String encodedData) {
        requireNamespaceData(encodedData);
        byte[] data = decode(encodedData);
        long maxSize = CortexLimits.bytes(ApsQuotas.table(), CortexLimits.RULES_FILE_SIZE);
        if (data.length > maxSize) {
            throw invalid("data", "The rule groups namespace definition file is " + data.length + " bytes; at most "
                    + maxSize + " are accepted.");
        }
        return ApsRulesFile.parse(data);
    }

    /** The stored namespace's rules file, or none for one stored without being read. */
    private static ApsRulesFile storedRules(RuleGroupsNamespace namespace) {
        try {
            return rulesFile(namespace.getEncodedData());
        } catch (AwsException e) {
            LOG.debugv("Rule groups namespace {0} holds no rules file Floci can read: {1}", namespace.getName(),
                    e.getMessage());
            return ApsRulesFile.NONE;
        }
    }

    /** Refuses a file that would give the workspace more rules than AMP's quota. */
    private void requireRuleCapacity(String region, String workspaceId, String name, ApsRulesFile file) {
        String prefix = namespaceKeyPrefix(region, workspaceId);
        long rules = file.rules();
        for (RuleGroupsNamespace other : namespaceStorage.scan(k -> k.startsWith(prefix))) {
            if (!name.equals(other.getName())) {
                rules += storedRules(other).rules();
            }
        }
        requireWithinQuota(CortexLimits.RULES_PER_WORKSPACE, rules, workspaceId, null);
    }

    /** Refuses a rule group evaluated more often than AMP's minimum rule evaluation interval allows. */
    private static void requireEvaluationIntervals(ApsRulesFile file, String workspaceId) {
        ApsQuotas.Quota quota = ApsQuotas.table().quota(CortexLimits.RULE_EVALUATION_INTERVAL);
        Duration minimum = Duration.ofSeconds(CortexLimits.seconds(ApsQuotas.table(),
                CortexLimits.RULE_EVALUATION_INTERVAL));
        for (ApsRulesFile.Group group : file.groups()) {
            // An interval of 0 is none: the group is evaluated at the default interval.
            if (group.interval() != null && !group.interval().isZero() && group.interval().compareTo(minimum) < 0) {
                refuse(quota, CortexLimits.RULE_EVALUATION_INTERVAL + " is " + minimum.toSeconds() + " seconds: the "
                        + "rule group " + group.name() + " is evaluated every " + group.interval().toMillis()
                        + " milliseconds.", workspaceId, "data");
            }
        }
    }

    /**
     * Refuses a value past one of AMP's quotas: as a quota exceeded when it is adjustable, naming its code, and
     * otherwise as invalid. {@code workspaceId} is the workspace it is counted in, or null for a count of workspaces;
     * {@code field} is the request member the value is, or null for a count across the workspace or Region.
     */
    private static void requireWithinQuota(String quotaName, long value, String workspaceId, String field) {
        ApsQuotas.Quota quota = ApsQuotas.table().quota(quotaName);
        if (value > quota.value()) {
            refuse(quota, quotaName + " is " + quota.value() + ": " + value + " exceeds it.", workspaceId, field);
        }
    }

    /**
     * The refusal of a request past {@code quota}. The quota of a workspace's contents names the workspace as the
     * resource; the workspaces per Region have none to name, which the model's resource members give no source for.
     * A quota that is not adjustable is a ValidationException of {@code field}, or of the whole request when null.
     */
    private static void refuse(ApsQuotas.Quota quota, String message, String workspaceId, String field) {
        if (!quota.adjustable()) {
            throw field != null ? ApsRequestShapes.invalidField(field, message)
                    : ApsRequestShapes.validation(message, "OTHER");
        }
        throw new AwsException("ServiceQuotaExceededException", message, 402, workspaceId == null
                ? Map.of("serviceCode", "aps", "quotaCode", quota.quotaCode())
                : Map.of("resourceId", workspaceId, "resourceType", "Workspace", "serviceCode", "aps",
                        "quotaCode", quota.quotaCode()));
    }

    private static byte[] decode(String encodedData) {
        try {
            return Base64.getDecoder().decode(encodedData);
        } catch (IllegalArgumentException e) {
            throw invalid("data", "data must be base64-encoded.");
        }
    }

    private static String tenant(PrometheusWorkspace workspace) {
        return tenant(AwsArnUtils.parse(workspace.getArn()).accountId(), workspace.getWorkspaceId());
    }

    /** The Cortex tenant of a workspace: {@code <accountId>_<workspaceId>}, as the data plane names it. */
    static String tenant(String accountId, String workspaceId) {
        return accountId + "_" + workspaceId;
    }

    private static AwsException invalid(String field, String message) {
        return ApsRequestShapes.invalidField(field, message);
    }

    // ── TagHandler: the shared /tags/{resourceArn} dispatcher routes aps ARNs here ──

    @Override
    public String serviceKey() {
        return "aps";
    }

    // AMP defines TagResource/UntagResource with a 200 response, not the dispatcher's default 204.
    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return Map.copyOf(taggableByArn(region, arn).tags());
    }

    @Override
    public synchronized void tagResource(String region, String arn, Map<String, String> tags) {
        // Per AMP's TagResource: keys must not begin with the reserved "aws:" prefix
        // (case-insensitive, matching the sibling checks in FisService and BatchService).
        for (String tagKey : tags.keySet()) {
            if (tagKey.regionMatches(true, 0, "aws:", 0, 4)) {
                throw invalid("tags", "Tag keys must not begin with aws:. Offending key: " + tagKey);
            }
        }
        Taggable taggable = taggableByArn(region, arn);
        Map<String, String> tagged = new HashMap<>(taggable.tags());
        tagged.putAll(tags);
        taggable.store().accept(tagged);
    }

    @Override
    public synchronized void untagResource(String region, String arn, List<String> tagKeys) {
        Taggable taggable = taggableByArn(region, arn);
        Map<String, String> untagged = new HashMap<>(taggable.tags());
        tagKeys.forEach(untagged::remove);
        taggable.store().accept(untagged);
    }

    /**
     * A resource's tags and how to store a new set of them. A tag change stores a whole new map in the resource's
     * volatile field, never changing a stored one, so a reader of the tags ({@link #storedTags}), which takes no lock,
     * sees one whole set; it does so under the service's lock, so two changes cannot lose each other's tags.
     */
    private record Taggable(Map<String, String> tags, Consumer<Map<String, String>> store) {
    }

    private Taggable taggableByArn(String region, String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw invalid(RESOURCE_ARN, "Invalid resource ARN: " + arn);
        }
        if (!"aps".equals(parsed.service()) || !region.equals(parsed.region())
                || !regionResolver.getAccountId().equals(parsed.accountId())) {
            throw invalid(RESOURCE_ARN, "The resource ARN does not belong to this AMP account and region: " + arn);
        }
        if (ApsScraperStore.SCRAPER_TYPE.equals(parsed.resourceType())) {
            return scraperTaggable(region, arn, parsed.resourceId());
        }
        if (ApsAnomalyDetectorStore.DETECTOR_TYPE.equals(parsed.resourceType())) {
            return detectorTaggable(region, arn, parsed.resource());
        }
        List<String> ids = resourceIds(parsed.resource());
        if (ids.size() == 1) {
            PrometheusWorkspace workspace = describeWorkspace(region, ids.get(0));
            return new Taggable(workspace.getTags(), tags -> {
                workspace.setTags(tags);
                storage.put(key(region, workspace.getWorkspaceId()), workspace);
            });
        }
        if (ids.size() == 2) {
            RuleGroupsNamespace namespace = describeRuleGroupsNamespace(region, ids.get(0), ids.get(1));
            return new Taggable(namespace.getTags(), tags -> {
                // A create's or put's answer gives the namespace's tags, so its pending receipt keeps the ones it set.
                settlePending(region, ids.get(0), CREATE_NAMESPACE, namespace.getCreateClientToken(),
                        namespaceReceipt(namespace));
                settlePending(region, ids.get(0), PUT_NAMESPACE, namespace.getPutClientToken(),
                        namespaceReceipt(namespace));
                namespace.setTags(tags);
                namespaceStorage.put(namespaceKey(region, ids.get(0), ids.get(1)), namespace);
            });
        }
        throw invalid(RESOURCE_ARN, "Tags are only supported on AMP workspaces, rule groups namespaces, scrapers"
                + " and anomaly detectors: " + arn);
    }

    /**
     * The tags of the anomaly detector {@code arn} names, {@code anomalydetector/<workspaceId>/<anomalyDetectorId>},
     * stored under the detector store's lock, which every write of a detector holds, so a tag change and the
     * detector's status change cannot lose each other.
     */
    private Taggable detectorTaggable(String region, String arn, String resource) {
        String[] ids = resource.split("/", -1);
        if (ids.length != 3) {
            throw invalid(RESOURCE_ARN, "Invalid anomaly detector ARN: " + arn);
        }
        describeWorkspace(region, ids[1]);
        String key = ApsAnomalyDetectorStore.key(region, ids[1], ids[2]);
        AnomalyDetector detector = detectors.detectors().get(key).filter(stored -> arn.equals(stored.getArn()))
                .orElseThrow(() -> ApsAnomalyDetectorService.detectorNotFound(ids[2]));
        return new Taggable(detector.getTags() == null ? Map.of() : detector.getTags(), tags -> {
            synchronized (detectors.lock()) {
                AnomalyDetector current = detectors.detectors().get(key)
                        .orElseThrow(() -> ApsAnomalyDetectorService.detectorNotFound(ids[2]));
                current.setTags(tags);
                detectors.detectors().put(key, current);
            }
        });
    }

    /**
     * The tags of the scraper {@code arn} names, stored under the scraper store's lock, which every write of a scraper
     * holds, so a tag change and the scraper's status change cannot lose each other.
     */
    private Taggable scraperTaggable(String region, String arn, String scraperId) {
        String key = ApsScraperStore.key(region, scraperId);
        Scraper scraper = scrapers.scrapers().get(key).filter(stored -> arn.equals(stored.getArn()))
                .orElseThrow(() -> scraperNotFound(scraperId));
        return new Taggable(scraper.getTags() == null ? Map.of() : scraper.getTags(), tags -> {
            synchronized (scrapers.lock()) {
                Scraper current = scrapers.scrapers().get(key).orElseThrow(() -> scraperNotFound(scraperId));
                current.setTags(tags);
                scrapers.scrapers().put(key, current);
            }
        });
    }

    static AwsException scraperNotFound(String scraperId) {
        return new AwsException("ResourceNotFoundException", "Scraper not found: " + scraperId, 404);
    }

    // ── StoredResourceArns: the tags IAM gives a resource-tag condition ──

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /**
     * A request names a workspace by the id AMP minted and a namespace by its workspace and name, which the table
     * fills into the ARN itself, so there is nothing to find by name.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /** Whether the workspace {@code workspaceArn} names exists, as {@link #workspaceAt} reads it. */
    public boolean workspaceExists(String workspaceArn) {
        return workspaceAt(workspaceArn).isPresent();
    }

    /**
     * The workspace {@code workspaceArn} names, read in the account and Region the ARN names, outside a request of that
     * account: a scraper's collector checks its destination by it.
     */
    Optional<PrometheusWorkspace> workspaceAt(String workspaceArn) {
        if (!AwsArnUtils.isArnFor(workspaceArn, "aps")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(workspaceArn);
        List<String> ids = resourceIds(parsed.resource());
        if (ids.size() != 1) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(storage, parsed.accountId(), key(parsed.region(), ids.get(0)))
                .filter(workspace -> workspaceArn.equals(workspace.getArn()));
    }

    /** The workspace of {@code accountId} in {@code region}, read outside a request of the account. */
    Optional<PrometheusWorkspace> workspaceIn(String accountId, String region, String workspaceId) {
        return AccountAwareStorageBackend.readInAccount(storage, accountId, key(region, workspaceId));
    }

    /** Every workspace of every account and Region, by the Cortex tenant {@link #tenant(String, String)} names. */
    Map<String, PrometheusWorkspace> workspacesByTenant() {
        Map<String, PrometheusWorkspace> workspaces = new HashMap<>();
        for (PrometheusWorkspace workspace : AccountAwareStorageBackend.valuesInEveryAccount(storage,
                key -> !key.startsWith(WORKSPACE_REQUEST_PREFIX))) {
            workspaces.put(tenant(workspace), workspace);
        }
        return workspaces;
    }

    /** The rule groups namespace {@code name} of a workspace of {@code accountId}, read outside its requests. */
    Optional<RuleGroupsNamespace> namespaceIn(String accountId, String region, String workspaceId, String name) {
        return AccountAwareStorageBackend.readInAccount(namespaceStorage, accountId,
                namespaceKey(region, workspaceId, name));
    }

    /**
     * The resource policy of the workspace {@code workspaceArn} names, read in the account and Region the ARN names, as
     * PutResourcePolicy stored it; none when the workspace does not exist there or has none. IAM reads it for a
     * request on the workspace from that account or another.
     */
    public Optional<String> resourcePolicyOf(String workspaceArn) {
        if (!workspaceExists(workspaceArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(workspaceArn);
        return AccountAwareStorageBackend.readInAccount(policyStorage, parsed.accountId(),
                        key(parsed.region(), resourceIds(parsed.resource()).getFirst()))
                .filter(policy -> policy.getPolicyDocument() != null)
                .map(this::policyAsKept);
    }

    /**
     * The tags of the workspace, rule groups namespace, scraper or anomaly detector whose ARN is {@code arn}, read in
     * place under its key in the Region the ARN names, in the request's account, where the handlers read: an ARN of
     * another account names none, but a workspace's, which callers of other accounts reach through its
     * Prometheus-compatible APIs ({@link #reachedWorkspace}), so IAM decides them on its own tags. A tag change stores
     * a whole new map in a volatile field, so the read, which takes no lock, is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "aps")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId()) && workspaceIdOf(parsed.resource()).isEmpty()) {
            return Map.of();
        }
        if (ApsScraperStore.SCRAPER_TYPE.equals(parsed.resourceType())) {
            return scrapers.scraperIn(parsed.accountId(), parsed.region(), parsed.resourceId())
                    .map(scraper -> tagsOf(arn, scraper.getArn(), scraper.getTags())).orElse(Map.of());
        }
        if (ApsAnomalyDetectorStore.DETECTOR_TYPE.equals(parsed.resourceType())) {
            // anomalydetector/<workspaceId>/<anomalyDetectorId>
            String[] detector = parsed.resource().split("/", -1);
            return detector.length != 3 ? Map.of() : detectors.detectorIn(parsed.accountId(),
                            ApsAnomalyDetectorStore.key(parsed.region(), detector[1], detector[2]))
                    .map(stored -> tagsOf(arn, stored.getArn(), stored.getTags())).orElse(Map.of());
        }
        List<String> ids = resourceIds(parsed.resource());
        if (ids.size() == 1) {
            return AccountAwareStorageBackend.readInAccount(storage, parsed.accountId(),
                            key(parsed.region(), ids.get(0)))
                    .map(workspace -> tagsOf(arn, workspace.getArn(), workspace.getTags())).orElse(Map.of());
        }
        if (ids.size() != 2) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(namespaceStorage, parsed.accountId(),
                        namespaceKey(parsed.region(), ids.get(0), ids.get(1)))
                .map(namespace -> tagsOf(arn, namespace.getArn(), namespace.getTags())).orElse(Map.of());
    }

    /**
     * A copy of a stored resource's tags, when its ARN, {@code storedArn}, is the one {@code arn} names: none for a
     * resource stored under the key with another ARN, or with no tags.
     */
    private static Map<String, String> tagsOf(String arn, String storedArn, Map<String, String> tags) {
        return arn.equals(storedArn) && tags != null ? new LinkedHashMap<>(tags) : Map.of();
    }

    /**
     * The id of the workspace an AMP ARN's resource names, read as {@link #resourceIds} reads it; none for a rule
     * groups namespace's or anything else.
     */
    static Optional<String> workspaceIdOf(String resource) {
        List<String> ids = resourceIds(resource);
        return ids.size() == 1 ? Optional.of(ids.getFirst()) : Optional.empty();
    }

    /**
     * The ids an AMP ARN's resource names: a workspace's id, or a rule groups namespace's workspace id and name; none
     * for anything else. Tag calls and IAM's tag lookup read an ARN alike.
     */
    private static List<String> resourceIds(String resource) {
        if (resource.startsWith(WORKSPACE_PREFIX) && resource.length() > WORKSPACE_PREFIX.length()) {
            return List.of(resource.substring(WORKSPACE_PREFIX.length()));
        }
        if (resource.startsWith(NAMESPACE_PREFIX)) {
            String[] parts = resource.substring(NAMESPACE_PREFIX.length()).split("/", 2);
            if (parts.length == 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
                return List.of(parts[0], parts[1]);
            }
        }
        return List.of();
    }

    // AMP is regional ("You can have one or more workspaces in each Region in your account"), so
    // the store is partitioned by request region, like CloudWatchLogsService's groupKey.
    private static String key(String region, String workspaceId) {
        return keyPrefix(region) + workspaceId;
    }

    private static String keyPrefix(String region) {
        return region + "::";
    }

    /** Whether {@code key} is a key {@link #key} gives workspace {@code workspaceId}, in any Region. */
    static boolean isWorkspaceKey(String key, String workspaceId) {
        // Request regions cannot contain ':', so the workspace ID is all that follows the first "::".
        int separator = key.indexOf("::");
        return separator >= 0 && key.substring(separator + 2).equals(workspaceId);
    }

    private static String workspaceRequestKey(String region, String clientToken) {
        return WORKSPACE_REQUEST_PREFIX + region + "::" + clientToken;
    }

    private static String namespaceKey(String region, String workspaceId, String name) {
        return namespaceKeyPrefix(region, workspaceId) + name;
    }

    private static String namespaceKeyPrefix(String region, String workspaceId) {
        return keyPrefix(region) + workspaceId + "::";
    }

    private static void requireNamespaceName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_NAMESPACE_NAME_LENGTH
                || !NAMESPACE_NAME.matcher(name).matches() || name.indexOf('/') >= 0) {
            throw invalid("name", "name must be 1 to " + MAX_NAMESPACE_NAME_LENGTH
                    + " characters matching " + NAMESPACE_NAME.pattern() + " and must not contain '/'.");
        }
    }

    private static void requireNamespaceData(String encodedData) {
        if (encodedData == null || encodedData.isEmpty()) {
            throw invalid("data", "data must not be empty.");
        }
    }

    // AMP strips leading/trailing blanks from every alias it accepts, including the list filter.
    private static String stripAlias(String alias) {
        return alias == null ? null : alias.strip();
    }
}
