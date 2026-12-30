package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.autoscaling.AutoScalingNotifications;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneDistribution;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceMaintenancePolicy;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationBlockDeviceMapping;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Provisions {@code AWS::AutoScaling::AutoScalingGroup} and
 * {@code AWS::AutoScaling::LaunchConfiguration}.
 *
 * <p>Extracted from the former CloudFormation monolith. The two types share a provisioner
 * because they share {@code AutoScalingService} and because a group names a launch configuration:
 * splitting them would put the same service behind two classes for no gain. The per-type
 * siblings {@link AutoScalingLifecycleHookCfnProvisioner} and
 * {@link AutoScalingScalingPolicyCfnProvisioner} stay separate: they attach to a group rather
 * than being one.
 *
 * <p>Both types delete by physical id alone, so the id-only delete override serves them.
 */
@ApplicationScoped
public class AutoScalingGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String GROUP = "AWS::AutoScaling::AutoScalingGroup";

    private static final String LAUNCH_CONFIGURATION = "AWS::AutoScaling::LaunchConfiguration";

    private static final Logger LOG = Logger.getLogger(AutoScalingGroupCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The shape AWS::AutoScaling::LaunchConfiguration's resource schema declares for MetadataOptions. */
    private static final String METADATA_OPTIONS =
            CfnPropertyTypes.propertyShape(LAUNCH_CONFIGURATION, "MetadataOptions");

    private final AutoScalingService autoScalingService;
    private final AutoScalingNotifications notifications;

    @Inject
    public AutoScalingGroupCfnProvisioner(AutoScalingService autoScalingService,
                                          AutoScalingNotifications notifications) {
        this.autoScalingService = autoScalingService;
        this.notifications = notifications;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(GROUP, LAUNCH_CONFIGURATION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case LAUNCH_CONFIGURATION -> provisionLaunchConfiguration(r, props, ctx);
            case GROUP -> provisionAutoScalingGroup(r, props, ctx);
            default -> throw unsupported(r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case LAUNCH_CONFIGURATION -> deleteLaunchConfiguration(region, physicalId);
            case GROUP -> deleteAutoScalingGroup(region, physicalId);
            default -> throw unsupported(resourceType);
        }
    }

    private void deleteAutoScalingGroup(String region, String physicalId) {
        try {
            autoScalingService.deleteAutoScalingGroup(region, physicalId, true);
        } catch (AwsException failure) {
            if (!"ValidationError".equals(failure.getErrorCode())
                    || !autoScalingService.describeAutoScalingGroups(region, List.of(physicalId)).isEmpty()) {
                throw failure;
            }
            LOG.debugv("Auto Scaling group {0} is already absent", physicalId);
        }
    }

    private void deleteLaunchConfiguration(String region, String physicalId) {
        try {
            autoScalingService.deleteLaunchConfiguration(region, physicalId);
        } catch (AwsException failure) {
            if (!"ValidationError".equals(failure.getErrorCode())
                    || !autoScalingService.describeLaunchConfigurations(region, List.of(physicalId)).isEmpty()) {
                throw failure;
            }
            LOG.debugv("Launch configuration {0} is already absent", physicalId);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        if (GROUP.equals(resource.getResourceType())) {
            String rawSnapshot = resource.getAttributes().remove(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
            if (rawSnapshot != null) {
                try {
                    AsgSnapshot snapshot = MAPPER.readValue(rawSnapshot, AsgSnapshot.class);
                    // UpdateAutoScalingGroup treats null as "leave unchanged". Restore an unset
                    // snapshot member with its API default instead; -1 removes DefaultInstanceWarmup.
                    // InstanceMaintenancePolicy clears with -1 on both percentages. The service-linked
                    // role, AZ distribution and capacity reservation members have no clearing value
                    // on UpdateAutoScalingGroup, so an unset snapshot member is cleared afterwards.
                    AsgOptionalFields optionalFields = new AsgOptionalFields(
                            snapshot.desiredCapacityType() != null ? snapshot.desiredCapacityType() : "units",
                            snapshot.capacityRebalance() != null ? snapshot.capacityRebalance() : false,
                            snapshot.maxInstanceLifetime() != null ? snapshot.maxInstanceLifetime() : 0,
                            snapshot.defaultInstanceWarmup() != null
                                    ? snapshot.defaultInstanceWarmup()
                                    : AsgOptionalFields.DEFAULT_INSTANCE_WARMUP_REMOVAL_SENTINEL,
                            snapshot.serviceLinkedRoleArn(),
                            snapshot.instanceMaintenancePolicy() != null
                                    ? snapshot.instanceMaintenancePolicy()
                                    : new InstanceMaintenancePolicy(InstanceMaintenancePolicy.REMOVAL_SENTINEL,
                                            InstanceMaintenancePolicy.REMOVAL_SENTINEL),
                            snapshot.availabilityZoneDistribution(),
                            snapshot.capacityReservationSpecification()
                    );
                    autoScalingService.updateAutoScalingGroup(
                            snapshot.region(),
                            snapshot.name(),
                            snapshot.launchConfigName(),
                            snapshot.launchTemplateId(),
                            snapshot.launchTemplateName(),
                            snapshot.launchTemplateVersion(),
                            snapshot.mixedInstancesPolicy(),
                            snapshot.minSize(),
                            snapshot.maxSize(),
                            snapshot.desiredCapacity(),
                            snapshot.cooldown(),
                            snapshot.availabilityZones(),
                            snapshot.subnetIds(),
                            snapshot.healthCheckType(),
                            snapshot.healthCheckGracePeriod(),
                            snapshot.terminationPolicies(),
                            optionalFields
                    );
                    clearUnsetSnapshotMembers(snapshot);
                    if (snapshot.enabledMetrics() != null) {
                        reconcileMetricsCollection(snapshot.region(), snapshot.name(), snapshot.enabledMetrics());
                    }
                    if (snapshot.notificationTypesByTopic() != null) {
                        notifications.replace(snapshot.region(), snapshot.name(),
                                snapshot.notificationTypesByTopic());
                    }
                    return true;
                } catch (Exception e) {
                    LOG.errorv("Could not restore Auto Scaling group update snapshot for {0}: {1}",
                            resource.getLogicalId(), e.getMessage());
                    return false;
                }
            }
        }
        return false;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @RegisterForReflection
    public record AsgSnapshot(
            String region,
            String name,
            String launchConfigName,
            String launchTemplateId,
            String launchTemplateName,
            String launchTemplateVersion,
            MixedInstancesPolicy mixedInstancesPolicy,
            Integer minSize,
            Integer maxSize,
            Integer desiredCapacity,
            Integer cooldown,
            List<String> availabilityZones,
            List<String> subnetIds,
            String healthCheckType,
            Integer healthCheckGracePeriod,
            List<String> terminationPolicies,
            String desiredCapacityType,
            Boolean capacityRebalance,
            Integer maxInstanceLifetime,
            Integer defaultInstanceWarmup,
            String serviceLinkedRoleArn,
            InstanceMaintenancePolicy instanceMaintenancePolicy,
            AvailabilityZoneDistribution availabilityZoneDistribution,
            CapacityReservationSpecification capacityReservationSpecification,
            List<String> enabledMetrics,
            Map<String, List<String>> notificationTypesByTopic
    ) {}

    private static IllegalStateException unsupported(String resourceType) {
        return new IllegalStateException(
                "AutoScalingGroupCfnProvisioner received an unsupported type: " + resourceType);
    }

    private void provisionLaunchConfiguration(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String explicitName = ctx.resolveOptional(props, "LaunchConfigurationName");
        String name = ctx.stablePhysicalName(explicitName, r.getLogicalId(), 255, false);
        List<LaunchConfigurationBlockDeviceMapping> mappings = blockDeviceMappings(props, ctx);
        LaunchTemplateData.MetadataOptions metadata = metadataOptions(props, ctx);
        LaunchConfiguration prior = existingEntity(ctx, ctx.priorPhysicalId(),
                n -> requireLaunchConfiguration(region, n));
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
            if (!ctx.changes(LAUNCH_CONFIGURATION, props).requiresReplacement()
                    && ctx.reusesPriorEntity(name) && prior != null) {
                return;
            }
            if (explicitName != null && !explicitName.isBlank() && ctx.reusesPriorEntity(name)) {
                throw CfnExceptions.customNamedReplacement(name);
            }
            if (explicitName == null || explicitName.isBlank()) {
                name = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
            }
        }
        Map<String, String> before = Map.copyOf(r.getAttributes());
        String associatePublicIp = ctx.resolveOptional(props, "AssociatePublicIpAddress");
        LaunchConfiguration lc = autoScalingService.createLaunchConfiguration(region, name,
                ctx.resolveOptional(props, "InstanceId"), ctx.resolveOptional(props, "ImageId"),
                ctx.resolveOptional(props, "InstanceType"), ctx.resolveOptional(props, "KeyName"),
                ctx.resolveStringList(props, "SecurityGroups"), ctx.resolveOptional(props, "UserData"),
                ctx.resolveOptional(props, "IamInstanceProfile"),
                associatePublicIp == null || associatePublicIp.isBlank() ? null
                        : Boolean.parseBoolean(associatePublicIp), null, mappings, metadata);
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", lc.getLaunchConfigurationArn());
        ReplacementCleanup.record(r, ctx, before);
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
        return ReplacementCleanup.complete(resource, this::delete);
    }

    /**
     * The block read against its schema types, as CloudFormation checks it before the handler sees
     * it: a value of the wrong type fails template validation, and a hop limit beyond 32 bits the
     * handler's model validation. Fn::If may select the block or AWS::NoValue, and a member set to
     * AWS::NoValue is absent.
     */
    private LaunchTemplateData.MetadataOptions metadataOptions(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("MetadataOptions")) {
            return null;
        }
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode node = types.read("MetadataOptions", props.get("MetadataOptions"), METADATA_OPTIONS);
        types.finish();
        if (node == null) {
            return null;
        }
        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setHttpTokens(blankToNull(JsonNodes.asText(node.path("HttpTokens"), null)));
        options.setHttpEndpoint(blankToNull(JsonNodes.asText(node.path("HttpEndpoint"), null)));
        JsonNode hopLimit = node.path("HttpPutResponseHopLimit");
        if (hopLimit.isInt()) {
            options.setHttpPutResponseHopLimit(JsonNodes.intValue(hopLimit));
        }
        return options;
    }

    private List<LaunchConfigurationBlockDeviceMapping> blockDeviceMappings(JsonNode props, ProvisionContext ctx) {
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode mappings = types.read("BlockDeviceMappings", props.get("BlockDeviceMappings"),
                CfnPropertyTypes.propertyShape(LAUNCH_CONFIGURATION, "BlockDeviceMappings"));
        types.finish();
        List<LaunchConfigurationBlockDeviceMapping> result = new ArrayList<>();
        if (mappings == null) {
            return result;
        }
        for (JsonNode mapping : mappings) {
            LaunchConfigurationBlockDeviceMapping value = new LaunchConfigurationBlockDeviceMapping();
            value.setDeviceName(JsonNodes.asText(mapping.path("DeviceName"), null));
            value.setVirtualName(JsonNodes.asText(mapping.path("VirtualName"), null));
            if (mapping.hasNonNull("NoDevice")) {
                value.setNoDevice(mapping.get("NoDevice").booleanValue(false));
            }
            JsonNode ebs = mapping.get("Ebs");
            if (ebs != null && !ebs.isNull()) {
                LaunchConfigurationBlockDeviceMapping.Ebs disk = new LaunchConfigurationBlockDeviceMapping.Ebs();
                disk.setSnapshotId(JsonNodes.asText(ebs.path("SnapshotId"), null));
                disk.setVolumeType(JsonNodes.asText(ebs.path("VolumeType"), null));
                if (ebs.hasNonNull("VolumeSize")) {
                    disk.setVolumeSize(JsonNodes.intValue(ebs.get("VolumeSize")));
                }
                if (ebs.hasNonNull("Iops")) {
                    disk.setIops(JsonNodes.intValue(ebs.get("Iops")));
                }
                if (ebs.hasNonNull("Throughput")) {
                    disk.setThroughput(JsonNodes.intValue(ebs.get("Throughput")));
                }
                if (ebs.hasNonNull("Encrypted")) {
                    disk.setEncrypted(ebs.get("Encrypted").booleanValue(false));
                }
                if (ebs.hasNonNull("DeleteOnTermination")) {
                    disk.setDeleteOnTermination(ebs.get("DeleteOnTermination").booleanValue(false));
                }
                value.setEbs(disk);
            }
            result.add(value);
        }
        return result;
    }

    private LaunchConfiguration requireLaunchConfiguration(String region, String name) {
        List<LaunchConfiguration> found = autoScalingService.describeLaunchConfigurations(region, List.of(name));
        if (found.isEmpty()) {
            throw new AwsException("ValidationError", "Launch configuration '" + name + "' not found.", 400);
        }
        return found.getFirst();
    }

    private void provisionAutoScalingGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String name = ctx.stablePhysicalName(ctx.resolveOptional(props, "AutoScalingGroupName"),
                r.getLogicalId(), 255, false);
        String launchConfigName = ctx.resolveOptional(props, "LaunchConfigurationName");
        String launchTemplateId = null;
        String launchTemplateName = null;
        String launchTemplateVersion = null;
        if (props != null && props.has("LaunchTemplate")) {
            JsonNode lt = props.get("LaunchTemplate");
            // Id and name are distinct lookup keys in Auto Scaling: passing an lt- id in the name slot
            // never matches a stored template.
            launchTemplateId = engine.resolve(lt.path("LaunchTemplateId"));
            launchTemplateName = engine.resolve(lt.path("LaunchTemplateName"));
            launchTemplateVersion = engine.resolve(lt.path("Version"));
        }
        MixedInstancesPolicy mixedInstancesPolicy = resolveMixedInstancesPolicy(props, engine);
        int minSize = parseIntProp(props, "MinSize", ctx, 0);
        int maxSize = parseIntProp(props, "MaxSize", ctx, 0);
        int desiredCapacity = parseIntProp(props, "DesiredCapacity", ctx, 0);
        int cooldown = parseIntProp(props, "Cooldown", ctx, 300);
        List<String> availabilityZones = ctx.resolveStringList(props, "AvailabilityZones");
        List<String> subnetIds = ctx.resolveStringList(props, "VPCZoneIdentifier");
        String healthCheckType = ctx.resolveOptional(props, "HealthCheckType");
        int healthCheckGracePeriod = parseIntProp(props, "HealthCheckGracePeriod", ctx, 0);
        List<String> terminationPolicies = ctx.resolveStringList(props, "TerminationPolicies");
        AsgOptionalFields optionalFields = resolveOptionalFields(props, ctx);
        List<String> metricsCollection = resolveMetricsCollection(props, ctx);
        Map<String, List<String>> topics = resolveNotificationConfigurations(props, ctx);
        notifications.validate(optionalFields.serviceLinkedRoleArn(), topics);

        // provision() re-runs on every UpdateStack, so a same-named group already on file must be
        // reconciled via UpdateAutoScalingGroup instead of re-created (createAutoScalingGroup throws
        // AlreadyExists). TargetGroupARNs/LoadBalancerNames/Tags aren't reconciled here: they need
        // their own attach/detach and tagging APIs that updateAutoScalingGroup doesn't cover.
        AutoScalingGroup prior = existingEntity(ctx, ctx.priorPhysicalId(), n -> requireAutoScalingGroup(region, n));
        AutoScalingGroup existing = ctx.reusesPriorEntity(name) ? prior : null;
        AutoScalingGroup asg;
        if (existing != null) {
            AsgSnapshot snapshot = new AsgSnapshot(
                    region,
                    name,
                    existing.getLaunchConfigurationName(),
                    existing.getLaunchTemplateId(),
                    existing.getLaunchTemplateName(),
                    existing.getLaunchTemplateVersion(),
                    existing.getMixedInstancesPolicy(),
                    existing.getMinSize(),
                    existing.getMaxSize(),
                    existing.getDesiredCapacity(),
                    existing.getDefaultCooldown(),
                    existing.getAvailabilityZones() != null ? List.copyOf(existing.getAvailabilityZones()) : List.of(),
                    existing.getSubnetIds() != null ? List.copyOf(existing.getSubnetIds()) : List.of(),
                    existing.getHealthCheckType(),
                    existing.getHealthCheckGracePeriod(),
                    existing.getTerminationPolicies() != null ? List.copyOf(existing.getTerminationPolicies()) : List.of(),
                    existing.getDesiredCapacityType(),
                    existing.getCapacityRebalance(),
                    existing.getMaxInstanceLifetime(),
                    existing.getDefaultInstanceWarmup(),
                    existing.getServiceLinkedRoleArn(),
                    existing.getInstanceMaintenancePolicy(),
                    existing.getAvailabilityZoneDistribution(),
                    existing.getCapacityReservationSpecification(),
                    existing.getEnabledMetrics() != null ? List.copyOf(existing.getEnabledMetrics()) : List.of(),
                    existing.getNotificationTypesByTopic()
            );
            try {
                r.getAttributes().put(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(snapshot));
            } catch (JacksonException e) {
                LOG.warnv("Could not serialize Auto Scaling group update snapshot for {0}: {1}",
                        r.getLogicalId(), e.getMessage());
            }

            autoScalingService.updateAutoScalingGroup(region, name,
                    blankToNull(launchConfigName),
                    blankToNull(launchTemplateId), blankToNull(launchTemplateName), blankToNull(launchTemplateVersion),
                    mixedInstancesPolicy, minSize, maxSize, desiredCapacity, cooldown,
                    availabilityZones, subnetIds, healthCheckType, healthCheckGracePeriod, terminationPolicies,
                    optionalFields);
            if (metricsCollection != null) {
                reconcileMetricsCollection(region, name, metricsCollection);
            }
            if (!topics.isEmpty() || ctx.previouslyDeclared("NotificationConfigurations")) {
                notifications.replace(region, name, topics);
            }
            asg = requireAutoScalingGroup(region, name);
        } else {
            asg = autoScalingService.createAutoScalingGroup(region, name,
                    blankToNull(launchConfigName),
                    blankToNull(launchTemplateId), blankToNull(launchTemplateName), blankToNull(launchTemplateVersion),
                    mixedInstancesPolicy, minSize, maxSize, desiredCapacity, cooldown,
                    availabilityZones, subnetIds,
                    ctx.resolveStringList(props, "TargetGroupARNs"),
                    ctx.resolveStringList(props, "LoadBalancerNames"),
                    healthCheckType, healthCheckGracePeriod, terminationPolicies,
                    resolveAsgTags(props, engine),
                    resolveAsgTagPropagation(props, engine),
                    optionalFields);
            if (metricsCollection != null && !metricsCollection.isEmpty()) {
                autoScalingService.enableMetricsCollection(region, name, metricsCollection,
                        AutoScalingService.METRICS_GRANULARITY);
            }
            if (!topics.isEmpty()) {
                notifications.replace(region, name, topics);
            }
            r.getAttributes().remove(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
        }
        // Ref returns the Auto Scaling group name.
        r.setPhysicalId(name);
        // AutoScalingGroupARN is the schema's only readOnlyProperty, so it is the attribute real
        // CloudFormation resolves. Arn is kept beside it because templates and tests here already
        // read that name, and dropping it would break them for no gain.
        r.getAttributes().put("AutoScalingGroupARN", asg.getAutoScalingGroupArn());
        r.getAttributes().put("Arn", asg.getAutoScalingGroupArn());
        ReplacementCleanup.record(r, ctx, attributesBefore, prior != null && !ctx.reusesPriorEntity(name));
    }

    private void clearUnsetSnapshotMembers(AsgSnapshot snapshot) {
        if (snapshot.serviceLinkedRoleArn() != null
                && snapshot.availabilityZoneDistribution() != null
                && snapshot.capacityReservationSpecification() != null) {
            return;
        }
        AutoScalingGroup group = requireAutoScalingGroup(snapshot.region(), snapshot.name());
        if (snapshot.serviceLinkedRoleArn() == null) {
            group.setServiceLinkedRoleArn(null);
        }
        if (snapshot.availabilityZoneDistribution() == null) {
            group.setAvailabilityZoneDistribution(null);
        }
        if (snapshot.capacityReservationSpecification() == null) {
            group.setCapacityReservationSpecification(null);
        }
        autoScalingService.saveAutoScalingGroupIfPresent(group);
    }

    private AutoScalingGroup requireAutoScalingGroup(String region, String name) {
        List<AutoScalingGroup> found = autoScalingService.describeAutoScalingGroups(region, List.of(name));
        if (found.isEmpty()) {
            throw new AwsException("ValidationError", "Auto Scaling group '" + name + "' not found.", 400);
        }
        return found.getFirst();
    }

    /**
     * The optional group properties the schema defines that Create/UpdateAutoScalingGroup also
     * carry. Absent stays null so an update overwrites only what the template set, which is what
     * {@code AsgOptionalFields.applyToExistingGroup} and the Query handler's
     * {@code UpdateAutoScalingGroup} both do.
     */
    private AsgOptionalFields resolveOptionalFields(JsonNode props, ProvisionContext ctx) {
        String capacityRebalance = ctx.resolveOptional(props, "CapacityRebalance");
        return new AsgOptionalFields(
                blankToNull(ctx.resolveOptional(props, "DesiredCapacityType")),
                capacityRebalance == null || capacityRebalance.isBlank()
                        ? null
                        : Boolean.parseBoolean(capacityRebalance),
                parseOptionalInt("MaxInstanceLifetime", ctx.resolveOptional(props, "MaxInstanceLifetime")),
                parseOptionalInt("DefaultInstanceWarmup", ctx.resolveOptional(props, "DefaultInstanceWarmup")),
                ctx.resolveOptional(props, "ServiceLinkedRoleARN"),
                resolveInstanceMaintenancePolicy(props, ctx),
                resolveAvailabilityZoneDistribution(props, ctx),
                resolveCapacityReservationSpecification(props, ctx));
    }

    private InstanceMaintenancePolicy resolveInstanceMaintenancePolicy(JsonNode props, ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "InstanceMaintenancePolicy", ctx);
        if (node == null) {
            return null;
        }
        return new InstanceMaintenancePolicy(
                parseOptionalInt("MinHealthyPercentage", ctx.resolveOptional(node, "MinHealthyPercentage")),
                parseOptionalInt("MaxHealthyPercentage", ctx.resolveOptional(node, "MaxHealthyPercentage")));
    }

    private AvailabilityZoneDistribution resolveAvailabilityZoneDistribution(JsonNode props, ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "AvailabilityZoneDistribution", ctx);
        if (node == null) {
            return null;
        }
        String strategy = blankToNull(ctx.resolveOptional(node, "CapacityDistributionStrategy"));
        return strategy != null ? new AvailabilityZoneDistribution(strategy) : null;
    }

    private CapacityReservationSpecification resolveCapacityReservationSpecification(JsonNode props,
                                                                                    ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "CapacityReservationSpecification", ctx);
        if (node == null) {
            return null;
        }
        String preference = blankToNull(ctx.resolveOptional(node, "CapacityReservationPreference"));
        if (preference == null) {
            throw new AwsException("ValidationError",
                    "CapacityReservationSpecification requires CapacityReservationPreference.", 400);
        }
        CapacityReservationSpecification specification = new CapacityReservationSpecification();
        specification.setCapacityReservationPreference(preference);
        JsonNode target = objectProperty(node, "CapacityReservationTarget", ctx);
        if (target != null) {
            specification.setCapacityReservationIds(ctx.resolveStringList(target, "CapacityReservationIds"));
            specification.setCapacityReservationResourceGroupArns(
                    ctx.resolveStringList(target, "CapacityReservationResourceGroupArns"));
        }
        return specification;
    }

    /**
     * The metric names that {@code MetricsCollection} enables, or {@code null} when the template
     * omits the property. The schema allows several entries. Their metric lists are merged, and an
     * entry naming no metrics stands for all of them, as it does on EnableMetricsCollection. The
     * schema requires {@code Granularity} on every entry.
     */
    private List<String> resolveMetricsCollection(JsonNode props, ProvisionContext ctx) {
        JsonNode node = props != null ? ctx.engine().resolveNode(props.get("MetricsCollection")) : null;
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> metrics = new ArrayList<>();
        for (JsonNode entry : node) {
            String granularity = blankToNull(ctx.resolveOptional(entry, "Granularity"));
            if (granularity == null) {
                throw new AwsException("ValidationError", "MetricsCollection requires Granularity.", 400);
            }
            if (!AutoScalingService.METRICS_GRANULARITY.equals(granularity)) {
                throw new AwsException("ValidationError", AutoScalingService.INVALID_GRANULARITY_MESSAGE, 400);
            }
            List<String> named = ctx.resolveStringList(entry, "Metrics");
            AutoScalingService.validateMetricNames(named);
            for (String metric : named.isEmpty() ? AutoScalingService.GROUP_METRICS : named) {
                if (!metrics.contains(metric)) {
                    metrics.add(metric);
                }
            }
        }
        return metrics;
    }

    /**
     * Makes the group's enabled metrics exactly {@code desired}, so an empty list disables them all.
     * A template that drops {@code MetricsCollection} altogether never reaches here and leaves
     * collection untouched.
     */
    private void reconcileMetricsCollection(String region, String name, List<String> desired) {
        autoScalingService.disableMetricsCollection(region, name, List.of());
        if (!desired.isEmpty()) {
            autoScalingService.enableMetricsCollection(region, name, desired,
                    AutoScalingService.METRICS_GRANULARITY);
        }
    }

    /** The notification types each topic of {@code NotificationConfigurations} is told of; empty without any. */
    private Map<String, List<String>> resolveNotificationConfigurations(JsonNode props, ProvisionContext ctx) {
        Map<String, List<String>> topics = new LinkedHashMap<>();
        JsonNode node = props != null ? ctx.engine().resolveNode(props.get("NotificationConfigurations")) : null;
        if (node == null || !node.isArray()) {
            return topics;
        }
        for (JsonNode entry : node) {
            List<String> types = ctx.resolveStringList(entry, "NotificationTypes");
            String topicArn = ctx.resolveOptional(entry, "TopicARN");
            topics.computeIfAbsent(topicArn == null ? "" : topicArn, ignored -> new ArrayList<>()).addAll(types);
        }
        return topics;
    }

    private JsonNode objectProperty(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode node = ctx.engine().resolveNode(props.get(name));
        return node != null && node.isObject() ? node : null;
    }

    /**
     * Builds the {@code MixedInstancesPolicy} of an Auto Scaling group from template properties, in the
     * same shape the Query API parser produces. Returns {@code null} when the property is absent, so
     * that the group falls back to its {@code LaunchTemplate} or {@code LaunchConfigurationName}.
     */
    private MixedInstancesPolicy resolveMixedInstancesPolicy(JsonNode props,
                                                             CloudFormationTemplateEngine engine) {
        if (props == null || !props.has("MixedInstancesPolicy") || props.get("MixedInstancesPolicy").isNull()) {
            return null;
        }
        JsonNode policyNode = props.get("MixedInstancesPolicy");
        MixedInstancesPolicy policy = new MixedInstancesPolicy();

        JsonNode launchTemplateNode = policyNode.path("LaunchTemplate");
        if (launchTemplateNode.isObject()) {
            MixedInstancesPolicy.LaunchTemplate launchTemplate = new MixedInstancesPolicy.LaunchTemplate();
            JsonNode specNode = launchTemplateNode.path("LaunchTemplateSpecification");
            if (specNode.isObject()) {
                MixedInstancesPolicy.LaunchTemplateSpecification specification =
                        new MixedInstancesPolicy.LaunchTemplateSpecification();
                specification.setLaunchTemplateId(blankToNull(engine.resolve(specNode.path("LaunchTemplateId"))));
                specification.setLaunchTemplateName(blankToNull(engine.resolve(specNode.path("LaunchTemplateName"))));
                specification.setVersion(blankToNull(engine.resolve(specNode.path("Version"))));
                launchTemplate.setLaunchTemplateSpecification(specification);
            }
            for (JsonNode overrideNode : launchTemplateNode.path("Overrides")) {
                String instanceType = engine.resolve(overrideNode.path("InstanceType"));
                if (instanceType != null && !instanceType.isBlank()) {
                    MixedInstancesPolicy.LaunchTemplateOverride override =
                            new MixedInstancesPolicy.LaunchTemplateOverride();
                    override.setInstanceType(instanceType);
                    override.setWeightedCapacity(overrideNode.hasNonNull("WeightedCapacity")
                            ? engine.resolve(overrideNode.get("WeightedCapacity"))
                            : null);
                    launchTemplate.getOverrides().add(override);
                }
            }
            policy.setLaunchTemplate(launchTemplate);
        }

        JsonNode distributionNode = policyNode.path("InstancesDistribution");
        if (distributionNode.isObject()) {
            MixedInstancesPolicy.InstancesDistribution distribution =
                    new MixedInstancesPolicy.InstancesDistribution();
            distribution.setOnDemandBaseCapacity(parseOptionalInt("OnDemandBaseCapacity",
                    engine.resolve(distributionNode.path("OnDemandBaseCapacity"))));
            distribution.setOnDemandPercentageAboveBaseCapacity(
                    parseOptionalInt("OnDemandPercentageAboveBaseCapacity",
                            engine.resolve(distributionNode.path("OnDemandPercentageAboveBaseCapacity"))));
            distribution.setSpotAllocationStrategy(
                    blankToNull(engine.resolve(distributionNode.path("SpotAllocationStrategy"))));
            policy.setInstancesDistribution(distribution);
        }
        return policy;
    }

    /**
     * Reads an optional integer property. A value that is present but not a number is a template
     * error, and AWS rejects it rather than treating it as absent.
     */
    private Integer parseOptionalInt(String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "Value of property " + field + " must be an integer.", 400);
        }
    }

    private int parseIntProp(JsonNode props, String name, ProvisionContext ctx, int fallback) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private Map<String, String> resolveAsgTags(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = props != null ? engine.resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = engine.resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.put(key, engine.resolve(tag.path("Value")));
                }
            }
        }
        return tags;
    }

    private Map<String, Boolean> resolveAsgTagPropagation(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, Boolean> propagation = new LinkedHashMap<>();
        JsonNode tagsNode = props != null ? engine.resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = engine.resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    propagation.put(key, Boolean.parseBoolean(engine.resolve(tag.path("PropagateAtLaunch"))));
                }
            }
        }
        return propagation;
    }

    /**
     * Looks up {@code name} when this is an update re-invocation for the same physical entity,
     * returning {@code null} on a fresh create, on a rename (which the caller handles as a
     * replacement), or when the entity is missing on the backend despite the stack still
     * remembering a physical id, for instance because it was deleted out of band.
     */
    private <T> T existingEntity(ProvisionContext ctx, String name, Function<String, T> lookup) {
        if (!ctx.reusesPriorEntity(name)) {
            return null;
        }
        try {
            return lookup.apply(name);
        } catch (AwsException notFound) {
            // Expected when the resource was deleted out of band since the prior update; the
            // caller falls back to creating it fresh under the same name.
            LOG.debugv(notFound, "No existing {0} found on file, falling back to create", name);
            return null;
        }
    }

    private String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value;
    }
}
