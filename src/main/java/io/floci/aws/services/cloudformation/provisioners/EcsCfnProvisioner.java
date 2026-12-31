package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ClusterSetting;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.FirelensConfiguration;
import io.floci.aws.services.ecs.model.HealthCheck;
import io.floci.aws.services.ecs.model.KeyValuePair;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.RuntimePlatform;
import io.floci.aws.services.ecs.model.Secret;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for the ECS core types, {@code AWS::ECS::Cluster},
 * {@code AWS::ECS::TaskDefinition} and {@code AWS::ECS::Service}, moved out of the
 * former CloudFormation monolith's switch. Capacity providers live in
 * {@link EcsCapacityCfnProvisioner}.
 */
@ApplicationScoped
public class EcsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(EcsCfnProvisioner.class);

    private static final String CLUSTER = "AWS::ECS::Cluster";
    private static final String TASK_DEFINITION = "AWS::ECS::TaskDefinition";
    private static final String SERVICE = "AWS::ECS::Service";
    private static final Set<String> PROPAGATE_TAGS =
            Set.of(EcsService.PROPAGATE_TAGS_SERVICE, EcsService.PROPAGATE_TAGS_TASK_DEFINITION);
    /** The service tag keys the last deployment wrote: the next update removes the ones its template omits. */
    static final String SERVICE_TAG_KEYS_ATTR = "__FlociEcsServiceTagKeys";
    /** The same for a task definition. */
    static final String TASK_DEFINITION_TAG_KEYS_ATTR = "__FlociEcsTaskDefinitionTagKeys";
    /** The task definition tags an update changed in place, for its rollback. */
    static final String TASK_DEFINITION_TAGS_SNAPSHOT_ATTR = "__FlociEcsTaskDefinitionTagsSnapshot";
    /** The two records above, for a cluster. */
    static final String CLUSTER_TAG_KEYS_ATTR = "__FlociEcsClusterTagKeys";
    static final String CLUSTER_TAGS_SNAPSHOT_ATTR = "__FlociEcsClusterTagsSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<List<ClusterSetting>> SETTINGS = new TypeReference<>() { };
    private static final ApiShapeConverter.Rules API_SHAPE = new ApiShapeConverter.Rules(
            Map.of("EFSVolumeConfiguration", "efsVolumeConfiguration",
                    "FSxWindowsFileServerVolumeConfiguration", "fsxWindowsFileServerVolumeConfiguration",
                    "S3FilesVolumeConfiguration", "s3filesVolumeConfiguration",
                    "FilesystemId", "fileSystemId", "IAM", "iam"),
            Set.of("DriverOpts", "Labels"), Set.of("TransitEncryptionPort"), false);

    private final EcsService ecsService;
    private final EcsJsonHandler ecsJsonHandler;

    @Inject
    public EcsCfnProvisioner(EcsService ecsService, EcsJsonHandler ecsJsonHandler) {
        this.ecsService = ecsService;
        this.ecsJsonHandler = ecsJsonHandler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLUSTER, TASK_DEFINITION, SERVICE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case CLUSTER -> provisionCluster(r, props, ctx);
            case TASK_DEFINITION -> provisionTaskDefinition(r, props, ctx);
            case SERVICE -> provisionService(r, props, ctx);
            default -> throw new IllegalStateException("EcsCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            // Only the service's own not-found code is tolerated: a real failure such as
            // ClusterContainsTasksException must still fail the stack delete (#1634).
            case CLUSTER -> CfnDeletes.safeDelete("ECS cluster", physicalId,
                    () -> ecsService.deleteCluster(physicalId, region), "ClusterNotFoundException");
            // An already-missing task definition, for example after a persistent restore that
            // dropped ECS state, surfaces as ClientException "Unable to describe task definition".
            case TASK_DEFINITION -> CfnDeletes.safeDelete("ECS task definition", physicalId,
                    () -> ecsService.deregisterTaskDefinition(physicalId, region), "ClientException");
            case SERVICE -> deleteService(physicalId, region);
            default -> { }
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
        resource.getAttributes().remove(TASK_DEFINITION_TAGS_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CLUSTER_TAGS_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(TASK_DEFINITION_TAGS_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CLUSTER_TAGS_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * When a settings update and its own restore both failed, the snapshot is left on the attempted
     * resource only, and the engine puts back the resource it held before. Carried over, it lets
     * ContinueUpdateRollback retry the restore through {@link #rollbackUpdate} instead of finding
     * nothing to put back. A restore that succeeded removed it, so it is here only after a failed one.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        String snapshot = attempted.getAttributes().get(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
        if (snapshot != null) {
            previous.getAttributes().put(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR, snapshot);
        }
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, TASK_DEFINITION_TAGS_SNAPSHOT_ATTR,
                CLUSTER_TAGS_SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record. Without one, a cluster puts back the
     * settings and tags snapshots its update took; with no snapshot the update changed neither, and
     * the name is create-only, so the idempotent create changed nothing. A task definition without a
     * record kept its revision, and gets back the tags the update changed. A service without one was
     * updated in place, and putting that back needs a snapshot this provisioner does not keep, so the
     * engine reports it as not rolled back, as it did for the switch.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        if (TASK_DEFINITION.equals(resource.getResourceType())) {
            return restoreTags(resource, resource.getPhysicalId(), TASK_DEFINITION_TAG_KEYS_ATTR,
                    TASK_DEFINITION_TAGS_SNAPSHOT_ATTR);
        }
        restoreCluster(resource);
        return CLUSTER.equals(resource.getResourceType());
    }

    private void restoreCluster(StackResource resource) {
        restoreTags(resource, resource.getAttributes().get("Arn"), CLUSTER_TAG_KEYS_ATTR, CLUSTER_TAGS_SNAPSHOT_ATTR);
        restoreSettingsSnapshot(resource);
    }

    private void restoreSettingsSnapshot(StackResource resource) {
        String rawSnapshot = resource.getAttributes().get(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(rawSnapshot);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable ECS cluster settings snapshot for "
                    + resource.getLogicalId(), e);
        }
        ecsService.updateClusterSettings(resource.getPhysicalId(),
                MAPPER.convertValue(snapshot.get("settings"), SETTINGS), JsonNodes.asText(snapshot.get("region")));
        resource.getAttributes().remove(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
    }

    /**
     * The cluster name is create-only and the physical id, so a cluster that stays unnamed keeps
     * the name its first execution generated. Removing an explicit name replaces the cluster under
     * a freshly generated name. createCluster is idempotent, which is what makes an unchanged update
     * a no-op here, and why a create checks first that the name is free. A new cluster is created with
     * its declared {@code ClusterSettings} and {@code Tags}; an in-place update applies the ones that
     * differ and snapshots the prior ones for its rollback.
     */
    private void provisionCluster(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
        r.getAttributes().remove(CLUSTER_TAGS_SNAPSHOT_ATTR);
        Map<String, String> tags = EcsJsonHandler.requireTags(ctx.resolveTags(props, "Tags"));
        NamedChange change = ctx.changes(CLUSTER, props, ctx.resolveOptional(props, "ClusterName"),
                r.getLogicalId(), 255, false, UnaryOperator.identity());
        String clusterName = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces();
        List<ClusterSetting> settings = new ArrayList<>();
        JsonNode declared = props != null ? props.get("ClusterSettings") : null;
        JsonNode resolved = declared != null ? ctx.engine().resolveNode(declared) : null;
        if (resolved != null && resolved.isArray()) {
            for (JsonNode item : resolved) {
                // An entry that resolved to AWS::NoValue is not an object.
                if (item.isObject()) {
                    settings.add(new ClusterSetting(JsonNodes.asText(item.path("Name"), null), JsonNodes.asText(item.path("Value"), null)));
                }
            }
        }
        if (!inPlace && !ecsService.describeClusters(List.of(clusterName), ctx.region()).isEmpty()) {
            throw CfnExceptions.alreadyExists(CLUSTER, clusterName);
        }
        // A new cluster takes its settings at creation, so no later call can fail and leave it
        // behind; an in-place update has them applied below.
        EcsCluster cluster = ecsService.createCluster(clusterName, tags, settings, ctx.region());
        if (inPlace && !settings.isEmpty() && !settings.equals(cluster.getSettings())) {
            List<ClusterSetting> prior = cluster.getSettings() == null ? null : List.copyOf(cluster.getSettings());
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            snapshot.set("settings", MAPPER.valueToTree(prior));
            r.getAttributes().put(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR, snapshot.toString());
            try {
                ecsService.updateClusterSettings(clusterName, settings, ctx.region());
            } catch (RuntimeException failure) {
                unwindSettings(r, clusterName, prior, ctx.region(), failure);
                throw failure;
            }
        }
        if (inPlace) {
            updateTags(r, cluster.getClusterArn(), cluster.getTags(), tags, CLUSTER_TAG_KEYS_ATTR,
                    CLUSTER_TAGS_SNAPSHOT_ATTR, ctx, () -> restoreCluster(r));
        }
        r.setPhysicalId(cluster.getClusterName());
        r.getAttributes().put("Arn", cluster.getClusterArn());
        Ec2Tags.recordKeys(r, CLUSTER_TAG_KEYS_ATTR, tags);
    }

    /**
     * Puts back the settings the cluster had before a settings call that failed, which may have
     * changed them before failing. The engine restores the resource it held before the attempt,
     * which never carried the snapshot, so the rollback walker would skip {@link #rollbackUpdate}.
     * A restore that fails too is recorded as a rollback failure, which ends the update in
     * UPDATE_ROLLBACK_FAILED, and is attached to the original failure. The restore repeats the call
     * that just failed, so it can come back with that very exception, which cannot be suppressed
     * under itself.
     */
    private void unwindSettings(StackResource r, String clusterName, List<ClusterSetting> prior, String region,
                                RuntimeException failure) {
        try {
            ecsService.updateClusterSettings(clusterName, prior, region);
            r.getAttributes().remove(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
        } catch (RuntimeException unwindFailure) {
            String reason = "Could not restore the settings of ECS cluster " + clusterName + ": "
                    + unwindFailure.getMessage();
            LOG.warnv("{0}", reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
            if (unwindFailure != failure) {
                failure.addSuppressed(unwindFailure);
            }
        }
    }

    /**
     * An update that changes no create-only property keeps the revision and applies {@code Tags} to
     * it. Any other registers a fresh revision under the same family, as CloudFormation does on AWS;
     * the physical id is the new revision's ARN, and the displaced revision is deregistered once the
     * stack update commits. CloudFormation hands the properties to the ECS handler without template
     * validation, and they are read as it reads them, failing the resource where its model
     * validation does.
     */
    private void provisionTaskDefinition(StackResource r, JsonNode template, ProvisionContext ctx) {
        r.getAttributes().remove(TASK_DEFINITION_TAGS_SNAPSHOT_ATTR);
        JsonNode props = new CfnPropertyTypes.HandlerReader(ctx.engine()).read(TASK_DEFINITION, template);
        Map<String, String> tags = EcsJsonHandler.requireTags(ctx.resolveTags(props, "Tags"));
        TaskDefinition prior = ctx.changes(TASK_DEFINITION, template).requiresReplacement()
                ? null : priorTaskDefinition(ctx);
        if (prior != null) {
            r.setPhysicalId(prior.getTaskDefinitionArn());
            updateTags(r, r.getPhysicalId(), prior.getTags(), tags, TASK_DEFINITION_TAG_KEYS_ATTR,
                    TASK_DEFINITION_TAGS_SNAPSHOT_ATTR, ctx,
                    () -> restoreTags(r, r.getPhysicalId(), TASK_DEFINITION_TAG_KEYS_ATTR,
                            TASK_DEFINITION_TAGS_SNAPSHOT_ATTR));
        } else {
            registerTaskDefinition(r, props, tags, ctx);
        }
        r.getAttributes().put("TaskDefinitionArn", r.getPhysicalId());
        Ec2Tags.recordKeys(r, TASK_DEFINITION_TAG_KEYS_ATTR, tags);
    }

    /** The active revision an update starts from, or null when there is none to keep. */
    private TaskDefinition priorTaskDefinition(ProvisionContext ctx) {
        if (!ctx.isUpdate()) {
            return null;
        }
        try {
            TaskDefinition prior = ecsService.describeTaskDefinition(ctx.priorPhysicalId(), ctx.region());
            return prior != null && EcsService.STATUS_ACTIVE.equals(prior.getStatus()) ? prior : null;
        } catch (AwsException e) {
            if ("ClientException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /** Snapshots the tags it changes first, so its own failure or a later resource's puts them back. */
    private void updateTags(StackResource r, String arn, Map<String, String> current, Map<String, String> tags,
                            String keysAttr, String snapshotAttr, ProvisionContext ctx, Runnable undo) {
        Set<String> owned = Ec2Tags.ownedKeys(r, keysAttr, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        Ec2Tags.snapshotOwned(snapshot, owned, tags, Objects.requireNonNullElse(current, Map.of()),
                r.getAttributes().get(keysAttr));
        r.getAttributes().put(snapshotAttr, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, undo, () -> reconcileTags(arn, owned, tags));
    }

    private boolean restoreTags(StackResource resource, String arn, String keysAttr, String snapshotAttr) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, snapshotAttr);
        if (snapshot == null) {
            return false;
        }
        reconcileTags(arn, Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        Ec2Tags.restoreRecord(resource, keysAttr, snapshot);
        resource.getAttributes().remove(snapshotAttr);
        return true;
    }

    private void registerTaskDefinition(StackResource r, JsonNode props, Map<String, String> tags,
                                        ProvisionContext ctx) {
        String family = ctx.resolveOptional(props, "Family");
        if (family == null || family.isBlank()) {
            family = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }
        RegisterTaskDefinitionRequest request = new RegisterTaskDefinitionRequest();
        request.setFamily(family);
        request.setContainerDefinitions(parseContainerDefinitions(props.get("ContainerDefinitions"), ctx));
        JsonNode volumes = props.path("Volumes");
        request.setVolumes(ecsJsonHandler.parseVolumes(normalizeCfnEcsArray(volumes)));
        EcsJsonHandler.validateMountSources(request.getContainerDefinitions(), request.getVolumes());
        request.setNetworkMode(parseEnum(NetworkMode.class, ctx.resolveOptional(props, "NetworkMode")));
        request.setCpu(ctx.resolveOptional(props, "Cpu"));
        request.setMemory(ctx.resolveOptional(props, "Memory"));
        request.setTaskRoleArn(ctx.resolveOptional(props, "TaskRoleArn"));
        request.setExecutionRoleArn(ctx.resolveOptional(props, "ExecutionRoleArn"));
        request.setRequiresCompatibilities(ctx.resolveStringList(props, "RequiresCompatibilities"));
        request.setRuntimePlatform(parseRuntimePlatform(props.path("RuntimePlatform")));
        request.setTags(tags);

        r.setPhysicalId(ecsService.registerTaskDefinition(request, ctx.region()).getTaskDefinitionArn());
    }

    /**
     * The physical id is the service ARN, not the name, so the name an unnamed service got at
     * create time is read back from the {@code Name} attribute rather than the prior id. An update
     * that keeps the name and the cluster updates the service in place; a changed name or a
     * changed cluster (both create-only) is a replacement: the new service is created and the
     * displaced one deleted once the stack update commits, through the replacement cleanup. Either
     * way the resource completes only once the service is stable, as CloudFormation's does; an
     * in-place update that does not stabilize is put back on the prior configuration.
     * {@code AWS::ECS::Service} has no vendored property types, so a value a {@code String}
     * parameter gives arrives as text and is converted where ECS expects an integer or a boolean,
     * as CloudFormation's handler converts it (measured).
     */
    private void provisionService(StackResource r, JsonNode props, ProvisionContext ctx) {
        String clusterRef = ctx.resolveOptional(props, "Cluster");
        String taskDefinition = ctx.resolveOptional(props, "TaskDefinition");
        Integer desiredCount = parseDesiredCount(ctx.resolveOptional(props, "DesiredCount"));
        LaunchType launchType = parseEnum(LaunchType.class, ctx.resolveOptional(props, "LaunchType"));
        List<EcsLoadBalancer> loadBalancers =
                parseLoadBalancers(props != null ? props.get("LoadBalancers") : null, ctx);
        NetworkConfiguration networkConfiguration =
                parseNetworkConfiguration(props != null ? props.get("NetworkConfiguration") : null, ctx);
        Map<String, Object> deploymentConfiguration =
                parseDeploymentConfiguration(props != null ? props.get("DeploymentConfiguration") : null, ctx);
        List<CapacityProviderStrategyItem> capacityProviderStrategy =
                parseCapacityProviderStrategy(props != null ? props.get("CapacityProviderStrategy") : null, ctx);
        List<Map<String, Object>> serviceRegistries =
                parseServiceRegistries(props != null ? props.get("ServiceRegistries") : null, ctx);
        Boolean enableExecuteCommand = ctx.resolveOptionalBoolean(props, "EnableExecuteCommand");
        Boolean enableManagedTags = ctx.resolveOptionalBoolean(props, "EnableECSManagedTags");
        String propagateTags = parsePropagateTags(ctx.resolveOptionalWritten(props, "PropagateTags"));
        Integer healthCheckGracePeriod = ctx.resolveOptionalInt(props, "HealthCheckGracePeriodSeconds");
        Map<String, String> tags = EcsJsonHandler.requireTags(ctx.resolveTags(props, "Tags"));

        Set<String> dropped = ctx.changes(SERVICE, props).dropped();
        String priorName = r.getAttributes().get("Name");
        String serviceName = ctx.resolveOptional(props, "ServiceName");
        if (serviceName == null || serviceName.isBlank()) {
            serviceName = priorName;
        }
        if (serviceName == null || serviceName.isBlank()) {
            serviceName = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }

        EcsServiceModel svc;
        boolean inPlace = ctx.isUpdate() && serviceName.equals(priorName)
                && clusterName(clusterRef).equals(clusterOfServiceArn(ctx.priorPhysicalId()));
        UpdateServiceRequest restore;
        Runnable restoreTags = () -> { };
        boolean clearDeploymentConfiguration = false;
        boolean restoreDeploymentConfiguration = false;
        Map<String, Object> priorDeploymentConfiguration = null;
        if (inPlace) {
            UpdateServiceRequest update = new UpdateServiceRequest();
            update.setCluster(clusterRef);
            update.setService(serviceName);
            update.setTaskDefinition(taskDefinition);
            // A missing count is left out of the update, as AWS omits it, so the stored count stays.
            update.setDesiredCount(desiredCount);
            update.setNetworkConfiguration(networkConfiguration);
            update.setDeploymentConfiguration(deploymentConfiguration);
            // A dropped strategy or registries stay null, so the stored value stays; only a declared empty list clears it.
            update.setCapacityProviderStrategy(capacityProviderStrategy);
            update.setServiceRegistries(serviceRegistries);
            // Null when dropped too: AWS keeps the stored value of these four (measured).
            update.setEnableExecuteCommand(enableExecuteCommand);
            update.setEnableECSManagedTags(enableManagedTags);
            update.setPropagateTags(propagateTags);
            update.setHealthCheckGracePeriodSeconds(healthCheckGracePeriod);
            clearDeploymentConfiguration = deploymentConfiguration == null
                    && dropped.contains("DeploymentConfiguration");
            // Built before updateService, which changes this same model in place.
            EcsServiceModel prior = ecsService.serviceByArn(ctx.priorPhysicalId());
            restore = restoreRequest(update, prior);
            priorDeploymentConfiguration = prior == null ? null : prior.getDeploymentConfiguration();
            restoreDeploymentConfiguration = prior != null
                    && (deploymentConfiguration != null || clearDeploymentConfiguration);
            // Before updateService, so the tasks it starts get the new tags when the service propagates them.
            if (prior != null) {
                restoreTags = reconcileServiceTags(r, prior, tags, ctx);
            }
            try {
                svc = ecsService.updateService(update, ctx.region());
            } catch (RuntimeException refused) {
                restoreInPlace(r, refused, restoreTags);
                throw refused;
            }
        } else {
            CreateServiceRequest create = new CreateServiceRequest();
            create.setCluster(clusterRef);
            create.setServiceName(serviceName);
            create.setTaskDefinition(taskDefinition);
            create.setDesiredCount(desiredCount != null ? desiredCount : 1);
            create.setLaunchType(launchType);
            create.setLoadBalancers(loadBalancers);
            create.setNetworkConfiguration(networkConfiguration);
            create.setDeploymentConfiguration(deploymentConfiguration);
            create.setCapacityProviderStrategy(
                    capacityProviderStrategy != null && capacityProviderStrategy.isEmpty() ? null : capacityProviderStrategy);
            create.setServiceRegistries(serviceRegistries);
            create.setEnableExecuteCommand(Boolean.TRUE.equals(enableExecuteCommand));
            create.setEnableECSManagedTags(Boolean.TRUE.equals(enableManagedTags));
            create.setPropagateTags(propagateTags);
            create.setHealthCheckGracePeriodSeconds(healthCheckGracePeriod);
            create.setTags(tags);
            restore = null;
            svc = ecsService.createService(create, ctx.region());
        }

        r.setPhysicalId(svc.getServiceArn());
        r.getAttributes().put("Name", svc.getServiceName());
        r.getAttributes().put("ServiceArn", svc.getServiceArn());
        Ec2Tags.recordKeys(r, SERVICE_TAG_KEYS_ATTR, tags);
        if (inPlace) {
            String service = serviceName;
            Runnable restorePriorTags = restoreTags;
            boolean clearedDeploymentConfiguration = clearDeploymentConfiguration;
            boolean restoredDeploymentConfiguration = restoreDeploymentConfiguration;
            Map<String, Object> priorConfiguration = priorDeploymentConfiguration;
            try {
                if (deploymentConfiguration != null) {
                    ecsService.replaceServiceDeploymentConfiguration(
                            clusterRef, service, deploymentConfiguration, ctx.region());
                }
                if (clearedDeploymentConfiguration) {
                    ecsService.replaceServiceDeploymentConfiguration(clusterRef, service, null, ctx.region());
                }
                ecsService.awaitServiceStable(svc);
            } catch (RuntimeException failure) {
                restoreInPlace(r, failure, () -> {
                    restorePriorTags.run();
                    EcsServiceModel restored = ecsService.updateService(restore, ctx.region());
                    // After updateService, so the exact prior value, none included, is what stays.
                    if (restoredDeploymentConfiguration) {
                        ecsService.replaceServiceDeploymentConfiguration(
                                clusterRef, service, priorConfiguration, ctx.region());
                    }
                    ecsService.awaitServiceStable(restored);
                });
                throw failure;
            }
        } else {
            awaitCreatedServiceStable(r, svc, ctx);
        }
    }

    /** The {@code PropagateTags} a template may declare: the type has no {@code NONE}, unlike the ECS API. */
    private static String parsePropagateTags(String value) {
        if (value != null && !PROPAGATE_TAGS.contains(value)) {
            throw CfnPropertyTypes.modelValidation("#/PropagateTags: " + value + " is not a valid enum value)");
        }
        return value;
    }

    /**
     * Drives the tags the stack owns on {@code prior} to {@code tags}, keeping the ones added outside the stack.
     * Returns what puts the changed tags back, for an update that fails.
     */
    private Runnable reconcileServiceTags(StackResource r, EcsServiceModel prior, Map<String, String> tags,
                                          ProvisionContext ctx) {
        String arn = prior.getServiceArn();
        Set<String> owned = Ec2Tags.ownedKeys(r, SERVICE_TAG_KEYS_ATTR, ctx);
        Set<String> touched = Ec2Tags.touched(owned, tags);
        Map<String, String> priorTags =
                CfnRollback.valuesOf(Objects.requireNonNullElse(prior.getTags(), Map.of()), touched);
        reconcileTags(arn, owned, tags);
        return () -> reconcileTags(arn, touched, priorTags);
    }

    private void reconcileTags(String arn, Set<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> ecsService.untagResource(arn, dropped),
                declared -> ecsService.tagResource(arn, declared));
    }

    /**
     * The update that puts {@code prior} back on what {@code update} changed: its task definition
     * and network configuration, and each setting the update declared, the desired count among
     * them. A capacity provider strategy or service registries the service did not have are put
     * back empty, so a registry the update added is deregistered; a setting the update left
     * unchanged is left unchanged again, so the restore rolls no deployment for registries nobody
     * touched. The deployment configuration is not here: updateService cannot put back none, so
     * the caller restores it exactly through replaceServiceDeploymentConfiguration.
     */
    private static UpdateServiceRequest restoreRequest(UpdateServiceRequest update, EcsServiceModel prior) {
        UpdateServiceRequest restore = new UpdateServiceRequest();
        restore.setCluster(update.getCluster());
        restore.setService(update.getService());
        if (prior == null) {
            return restore;
        }
        restore.setTaskDefinition(prior.getTaskDefinition());
        if (update.getDesiredCount() != null) {
            restore.setDesiredCount(prior.getDesiredCount());
        }
        restore.setNetworkConfiguration(prior.getNetworkConfiguration());
        if (update.getCapacityProviderStrategy() != null) {
            restore.setCapacityProviderStrategy(Objects.requireNonNullElse(prior.getCapacityProviderStrategy(), List.of()));
        }
        if (update.getServiceRegistries() != null) {
            restore.setServiceRegistries(Objects.requireNonNullElse(prior.getServiceRegistries(), List.of()));
        }
        if (update.getEnableExecuteCommand() != null) {
            restore.setEnableExecuteCommand(prior.isEnableExecuteCommand());
        }
        if (update.getEnableECSManagedTags() != null) {
            restore.setEnableECSManagedTags(prior.isEnableECSManagedTags());
        }
        if (update.getPropagateTags() != null) {
            restore.setPropagateTags(
                    Objects.requireNonNullElse(prior.getPropagateTags(), EcsService.PROPAGATE_TAGS_NONE));
        }
        if (update.getHealthCheckGracePeriodSeconds() != null) {
            restore.setHealthCheckGracePeriodSeconds(
                    Objects.requireNonNullElse(prior.getHealthCheckGracePeriodSeconds(), 0));
        }
        return restore;
    }

    /**
     * Puts a service updated in place back on the configuration {@link #restoreRequest} captured
     * when the update does not stabilize, and waits for the restored configuration to stabilize,
     * as CloudFormation's rollback does. An update ECS refuses changed only the service's tags, so
     * {@code restore} puts just those back. CloudFormationService restores the prior resource record
     * and reports the rollback complete unless told otherwise, so without this the stack would
     * claim a rollback while ECS still runs the failed configuration. A restore that fails or does
     * not stabilize is attached to the original failure and recorded as a rollback failure.
     */
    private void restoreInPlace(StackResource r, RuntimeException failure, Runnable restore) {
        try {
            restore.run();
        } catch (RuntimeException restoreFailure) {
            String reason = "Could not restore " + r.getPhysicalId() + " after a failed update: "
                    + restoreFailure.getMessage();
            LOG.warnv("{0}", reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
            if (restoreFailure != failure) {
                failure.addSuppressed(restoreFailure);
            }
        }
    }

    /**
     * Waits for a service this provision created to stabilize, as CloudFormation does before it
     * reports the resource complete. The resource is marked as owned meanwhile, so a service that
     * never stabilizes is deleted by the create rollback. A replacement created by a stack update
     * is removed here instead: the engine restores the prior resource and never learns the new ARN.
     */
    private void awaitCreatedServiceStable(StackResource r, EcsServiceModel svc, ProvisionContext ctx) {
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        try {
            ecsService.awaitServiceStable(svc);
        } catch (RuntimeException failure) {
            if (ctx.isUpdate()) {
                unwindReplacement(r, ctx.region(), failure);
            }
            throw failure;
        }
        r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
    }

    private void unwindReplacement(StackResource r, String region, RuntimeException failure) {
        try {
            deleteService(r.getPhysicalId(), region);
            r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
            String reason = "Could not remove " + r.getPhysicalId() + ", the replacement created for "
                    + r.getLogicalId() + " by a failed update: " + cleanupFailure.getMessage();
            LOG.warnv("{0}", reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    /** The cluster name a template value addresses: a name, an ARN's last segment, or the default. */
    private static String clusterName(String clusterRef) {
        if (clusterRef == null || clusterRef.isBlank()) {
            return "default";
        }
        int slash = clusterRef.lastIndexOf('/');
        return AwsArnUtils.looksLikeArn(clusterRef) && slash >= 0 ? clusterRef.substring(slash + 1) : clusterRef;
    }

    /** The cluster segment of {@code service/<cluster>/<name>}; the legacy {@code service/<name>} form is the default. */
    private static String clusterOfServiceArn(String serviceArn) {
        try {
            String[] segments = AwsArnUtils.parse(serviceArn).resource().split("/");
            return segments.length == 3 ? segments[1] : "default";
        } catch (IllegalArgumentException e) {
            return "default";
        }
    }

    /**
     * Floci service ARNs embed the cluster, {@code arn:aws:ecs:<region>:<acct>:service/<cluster>/<service>},
     * so both are parsed out and the right cluster's tasks get stopped during teardown.
     */
    private void deleteService(String serviceArn, String region) {
        String clusterRef = null;
        String serviceName = serviceArn;
        try {
            String[] segments = AwsArnUtils.parse(serviceArn).resource().split("/");
            if (segments.length == 3) {
                clusterRef = segments[1];
                serviceName = segments[2];
            } else if (segments.length == 2) {
                serviceName = segments[1];
            }
        } catch (IllegalArgumentException e) {
            LOG.debugv("ECS service id {0} is not an ARN, deleting it as a bare service name", serviceArn);
        }
        final String cluster = clusterRef;
        final String name = serviceName;
        CfnDeletes.safeDelete("ECS service", serviceArn,
                () -> ecsService.deleteService(cluster, name, true, region), "ServiceNotFoundException");
    }

    private List<ContainerDefinition> parseContainerDefinitions(JsonNode node, ProvisionContext ctx) {
        List<ContainerDefinition> result = new ArrayList<>();
        if (node == null || node.isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return result;
        }
        for (JsonNode item : resolved) {
            ContainerDefinition def = new ContainerDefinition();
            def.setName(JsonNodes.asText(item.path("Name"), null));
            def.setImage(JsonNodes.asText(item.path("Image"), null));
            def.setEssential(JsonNodes.asBoolean(item.path("Essential"), true));
            if (item.hasNonNull("Cpu")) {
                def.setCpu(JsonNodes.asInt(item.path("Cpu"), 0));
            }
            if (item.hasNonNull("Memory")) {
                def.setMemory(JsonNodes.asInt(item.path("Memory"), 0));
            }
            if (item.hasNonNull("MemoryReservation")) {
                def.setMemoryReservation(JsonNodes.asInt(item.path("MemoryReservation"), 0));
            }
            def.setPortMappings(parsePortMappings(item.path("PortMappings")));
            def.setMountPoints(ecsJsonHandler.parseMountPoints(normalizeCfnEcsArray(item.path("MountPoints"))));
            def.setEnvironment(parseEnvironment(item.path("Environment")));
            def.setSecrets(parseSecrets(item.path("Secrets")));
            def.setLogConfiguration(parseLogConfiguration(item.path("LogConfiguration")));
            def.setFirelensConfiguration(parseFirelensConfiguration(item.path("FirelensConfiguration")));
            Map<String, Object> linuxParameters = parseLinuxParameters(item.path("LinuxParameters"));
            if (linuxParameters != null) {
                Map<String, Object> unparsed = new LinkedHashMap<>();
                unparsed.put("linuxParameters", linuxParameters);
                def.setUnparsed(unparsed);
            }
            if (item.path("Command").isArray()) {
                def.setCommand(toStringList(item.path("Command")));
            }
            if (item.path("EntryPoint").isArray()) {
                def.setEntryPoint(toStringList(item.path("EntryPoint")));
            }
            if (item.hasNonNull("User")) {
                def.setUser(JsonNodes.asText(item.path("User")));
            }
            def.setHealthCheck(parseHealthCheck(item.path("HealthCheck")));
            result.add(def);
        }
        return result;
    }

    private static HealthCheck parseHealthCheck(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        return new HealthCheck(toStringList(node.path("Command")), optionalInt(node, "Interval"),
                optionalInt(node, "Timeout"), optionalInt(node, "Retries"), optionalInt(node, "StartPeriod"));
    }

    private static ArrayNode normalizeCfnEcsArray(JsonNode node) {
        ArrayNode result = MAPPER.createArrayNode();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                if (item.isObject()) {
                    result.add(ApiShapeConverter.convert(item, API_SHAPE));
                }
            });
        }
        return result;
    }

    private static Integer optionalInt(JsonNode node, String member) {
        return node.hasNonNull(member) ? JsonNodes.asInt(node.path(member), 0) : null;
    }

    private static RuntimePlatform parseRuntimePlatform(JsonNode node) {
        String cpuArchitecture = JsonNodes.asText(node.path("CpuArchitecture"), null);
        String operatingSystemFamily = JsonNodes.asText(node.path("OperatingSystemFamily"), null);
        if (cpuArchitecture == null && operatingSystemFamily == null) {
            return null;
        }
        return new RuntimePlatform(cpuArchitecture, operatingSystemFamily);
    }

    private static LogConfiguration parseLogConfiguration(JsonNode node) {
        if (node == null || !node.isObject() || !node.hasNonNull("LogDriver")) {
            return null;
        }
        return new LogConfiguration(JsonNodes.asText(node.path("LogDriver")),
                parseOptions(node.path("Options")),
                node.has("SecretOptions") ? parseSecrets(node.path("SecretOptions")) : null);
    }

    /**
     * A container's {@code LinuxParameters}, read as the ECS handler reads them, in the shape
     * RegisterTaskDefinition takes them, and kept where that path keeps them: among the
     * definition's unparsed members, under {@code linuxParameters}. So DescribeTaskDefinition shows
     * them and the Fargate rules on them apply, as for a definition registered through the API.
     * The devices and tmpfs lists are always sent, empty when the template has none, as
     * CloudFormation's handler sends them (measured).
     */
    private static Map<String, Object> parseLinuxParameters(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        JsonNode capabilities = node.path("Capabilities");
        if (capabilities.isObject()) {
            Map<String, Object> kernelCapabilities = new LinkedHashMap<>();
            putStringList(kernelCapabilities, "add", capabilities.path("Add"));
            putStringList(kernelCapabilities, "drop", capabilities.path("Drop"));
            result.put("capabilities", kernelCapabilities);
        }
        List<Map<String, Object>> devices = new ArrayList<>();
        for (JsonNode item : node.path("Devices")) {
            Map<String, Object> device = new LinkedHashMap<>();
            putValue(device, "hostPath", item.path("HostPath"));
            putValue(device, "containerPath", item.path("ContainerPath"));
            putStringList(device, "permissions", item.path("Permissions"));
            devices.add(device);
        }
        result.put("devices", devices);
        putValue(result, "initProcessEnabled", node.path("InitProcessEnabled"));
        putValue(result, "maxSwap", node.path("MaxSwap"));
        putValue(result, "sharedMemorySize", node.path("SharedMemorySize"));
        putValue(result, "swappiness", node.path("Swappiness"));
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (JsonNode item : node.path("Tmpfs")) {
            Map<String, Object> mount = new LinkedHashMap<>();
            putValue(mount, "containerPath", item.path("ContainerPath"));
            putStringList(mount, "mountOptions", item.path("MountOptions"));
            putValue(mount, "size", item.path("Size"));
            mounts.add(mount);
        }
        result.put("tmpfs", mounts);
        return result;
    }

    /** A member the template sets, as the text, integer or boolean the handler converted it to. */
    private static void putValue(Map<String, Object> target, String key, JsonNode value) {
        if (value.isString()) {
            target.put(key, value.stringValue(null));
        } else if (value.isInt()) {
            target.put(key, JsonNodes.intValue(value));
        } else if (value.isBoolean()) {
            target.put(key, value.booleanValue());
        }
    }

    private static void putStringList(Map<String, Object> target, String key, JsonNode value) {
        if (value.isArray()) {
            target.put(key, toStringList(value));
        }
    }

    private static FirelensConfiguration parseFirelensConfiguration(JsonNode node) {
        if (node == null || !node.isObject() || !node.hasNonNull("Type")) {
            return null;
        }
        return new FirelensConfiguration(JsonNodes.asText(node.path("Type")), parseOptions(node.path("Options")));
    }

    private static LinkedHashMap<String, String> parseOptions(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        LinkedHashMap<String, String> options = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(entry -> options.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return options;
    }

    private static List<PortMapping> parsePortMappings(JsonNode node) {
        List<PortMapping> result = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new PortMapping(JsonNodes.asInt(item.path("ContainerPort"), 0), JsonNodes.asInt(item.path("HostPort"), 0),
                    JsonNodes.asText(item.path("Protocol"), "tcp")));
        }
        return result;
    }

    private static List<KeyValuePair> parseEnvironment(JsonNode node) {
        List<KeyValuePair> result = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new KeyValuePair(JsonNodes.asText(item.path("Name")), JsonNodes.asText(item.path("Value"))));
        }
        return result;
    }

    private static List<Secret> parseSecrets(JsonNode node) {
        List<Secret> result = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return result;
        }
        for (JsonNode item : node) {
            result.add(new Secret(JsonNodes.asText(item.path("Name")), JsonNodes.asText(item.path("ValueFrom"))));
        }
        return result;
    }

    private static List<EcsLoadBalancer> parseLoadBalancers(JsonNode node, ProvisionContext ctx) {
        List<EcsLoadBalancer> result = new ArrayList<>();
        if (node == null || node.isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return result;
        }
        for (JsonNode item : resolved) {
            EcsLoadBalancer lb = new EcsLoadBalancer();
            if (item.hasNonNull("TargetGroupArn")) {
                lb.setTargetGroupArn(JsonNodes.asText(item.path("TargetGroupArn")));
            }
            if (item.hasNonNull("LoadBalancerName")) {
                lb.setLoadBalancerName(JsonNodes.asText(item.path("LoadBalancerName")));
            }
            if (item.hasNonNull("ContainerName")) {
                lb.setContainerName(JsonNodes.asText(item.path("ContainerName")));
            }
            if (item.hasNonNull("ContainerPort")) {
                lb.setContainerPort(JsonNodes.asInt(item.path("ContainerPort"), 0));
            }
            result.add(lb);
        }
        return result;
    }

    private static NetworkConfiguration parseNetworkConfiguration(JsonNode node, ProvisionContext ctx) {
        if (node == null || node.isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isObject() || !resolved.hasNonNull("AwsvpcConfiguration")) {
            return null;
        }
        JsonNode awsvpc = ctx.engine().omitNoValue(node).path("AwsvpcConfiguration");
        AwsVpcConfiguration awsvpcConfig = new AwsVpcConfiguration();
        awsvpcConfig.setSubnets(ctx.engine().resolveStringList(awsvpc.get("Subnets")));
        awsvpcConfig.setSecurityGroups(ctx.engine().resolveStringList(awsvpc.get("SecurityGroups")));
        JsonNode assignPublicIp = resolved.path("AwsvpcConfiguration").path("AssignPublicIp");
        if (!assignPublicIp.isMissingNode() && !assignPublicIp.isNull()) {
            awsvpcConfig.setAssignPublicIp(JsonNodes.asText(assignPublicIp));
        }
        NetworkConfiguration networkConfiguration = new NetworkConfiguration();
        networkConfiguration.setAwsvpcConfiguration(awsvpcConfig);
        return networkConfiguration;
    }

    private static List<Map<String, Object>> parseServiceRegistries(JsonNode node, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return null;
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode item : resolved) {
            // An entry that resolved to AWS::NoValue is not an object.
            if (item.isObject()) {
                Map<String, Object> registry = new LinkedHashMap<>();
                putText(registry, "registryArn", item, "RegistryArn");
                putInt(registry, "port", item, "Port");
                putText(registry, "containerName", item, "ContainerName");
                putInt(registry, "containerPort", item, "ContainerPort");
                result.add(registry);
            }
        }
        return result;
    }

    /** An empty list stays empty: an update clears the strategy with it, a create treats it as none. */
    private static List<CapacityProviderStrategyItem> parseCapacityProviderStrategy(JsonNode node,
                                                                                    ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return null;
        }
        List<CapacityProviderStrategyItem> result = new ArrayList<>();
        for (JsonNode item : resolved) {
            // An entry that resolved to AWS::NoValue is not an object.
            if (item.isObject()) {
                result.add(new CapacityProviderStrategyItem(JsonNodes.asText(item.path("CapacityProvider")),
                        JsonNodes.asInt(item.path("Weight"), 0), JsonNodes.asInt(item.path("Base"), 0)));
            }
        }
        return result;
    }

    /**
     * The members of a {@code DeploymentConfiguration} in the API's shape. Its canary, linear and
     * lifecycle hook members are not forwarded.
     */
    private static Map<String, Object> parseDeploymentConfiguration(JsonNode node, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        putInt(result, "maximumPercent", resolved, "MaximumPercent");
        putInt(result, "minimumHealthyPercent", resolved, "MinimumHealthyPercent");
        JsonNode breaker = resolved.path("DeploymentCircuitBreaker");
        if (breaker.isObject()) {
            Map<String, Object> circuitBreaker = new LinkedHashMap<>();
            putBoolean(circuitBreaker, "enable", breaker, "Enable");
            putBoolean(circuitBreaker, "rollback", breaker, "Rollback");
            putBoolean(circuitBreaker, "resetOnHealthyTask", breaker, "ResetOnHealthyTask");
            JsonNode threshold = breaker.path("ThresholdConfiguration");
            if (threshold.isObject()) {
                Map<String, Object> thresholdConfiguration = new LinkedHashMap<>();
                putText(thresholdConfiguration, "type", threshold, "Type");
                putInt(thresholdConfiguration, "value", threshold, "Value");
                circuitBreaker.put("thresholdConfiguration", thresholdConfiguration);
            }
            result.put("deploymentCircuitBreaker", circuitBreaker);
        }
        JsonNode alarms = resolved.path("Alarms");
        if (alarms.isObject()) {
            Map<String, Object> deploymentAlarms = new LinkedHashMap<>();
            if (alarms.hasNonNull("AlarmNames")) {
                // Read unresolved, so a list parameter is its items rather than their joined text,
                // unless an intrinsic such as Fn::Select produced the member and only the resolved value holds it.
                JsonNode names = ctx.engine().omitNoValue(node).path("Alarms").path("AlarmNames");
                deploymentAlarms.put("alarmNames", ctx.engine().resolveStringList(
                        names.isMissingNode() ? alarms.get("AlarmNames") : names));
            }
            putBoolean(deploymentAlarms, "enable", alarms, "Enable");
            putBoolean(deploymentAlarms, "rollback", alarms, "Rollback");
            result.put("alarms", deploymentAlarms);
        }
        putText(result, "strategy", resolved, "Strategy");
        putInt(result, "bakeTimeInMinutes", resolved, "BakeTimeInMinutes");
        return result;
    }

    private static void putText(Map<String, Object> target, String key, JsonNode source, String member) {
        if (source.hasNonNull(member)) {
            target.put(key, JsonNodes.asText(source.path(member)));
        }
    }

    private static void putInt(Map<String, Object> target, String key, JsonNode source, String member) {
        if (source.hasNonNull(member)) {
            target.put(key, JsonNodes.asInt(source.path(member), 0));
        }
    }

    private static void putBoolean(Map<String, Object> target, String key, JsonNode source, String member) {
        if (source.hasNonNull(member)) {
            target.put(key, Boolean.parseBoolean(JsonNodes.asText(source.path(member)).trim()));
        }
    }

    /** An absent or unknown enum value means "not set", as the switch arms treated it. */
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException e) {
            LOG.debugv("Ignoring unknown {0} value {1}", type.getSimpleName(), value);
            return null;
        }
    }

    /** An absent DesiredCount is null (1 at create, left out at update); anything present has to be an integer. */
    private static Integer parseDesiredCount(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "Value of property DesiredCount must be an integer.", 400);
        }
    }

    private static List<String> toStringList(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(v -> result.add(JsonNodes.asText(v)));
        }
        return result;
    }
}
