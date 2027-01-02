package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2HealthChecker;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2Service.ListenerCertificate;
import io.floci.aws.services.elbv2.PathPatternRegexValues;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * CloudFormation provisioning for the Elastic Load Balancing v2 types,
 * {@code AWS::ElasticLoadBalancingV2::LoadBalancer}, {@code TargetGroup}, {@code Listener},
 * {@code ListenerRule} and {@code ListenerCertificate}, the first four moved out of the former
 * CloudFormation monolith's switch.
 */
@ApplicationScoped
public class ElbV2CfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(ElbV2CfnProvisioner.class);

    private static final String LOAD_BALANCER = "AWS::ElasticLoadBalancingV2::LoadBalancer";
    private static final String TARGET_GROUP = "AWS::ElasticLoadBalancingV2::TargetGroup";
    private static final String LISTENER = "AWS::ElasticLoadBalancingV2::Listener";
    private static final String LISTENER_RULE = "AWS::ElasticLoadBalancingV2::ListenerRule";
    private static final String LISTENER_CERTIFICATE = "AWS::ElasticLoadBalancingV2::ListenerCertificate";
    /**
     * Each listener certificate physical id's record, a JSON object of physical id to its Region, the
     * certificates it declares and the ones it added to its listener. A delete removes exactly the
     * added ones, and an id a replacement displaced keeps its entry until its own removal, once the
     * update commits or when the replacement is rolled back.
     */
    private static final String LISTENER_CERTIFICATES_ATTR = "__FlociListenerCertificates";
    static final String HEALTH_UPDATE_SNAPSHOT_ATTR = "__FlociTargetGroupHealthUpdateSnapshot";
    /** The values the attributes an update changed had before it, a JSON object of key to value. */
    static final String ATTRIBUTES_UPDATE_SNAPSHOT_ATTR = "__FlociElbV2AttributesUpdateSnapshot";
    /** The tags an update changed on a resource it kept, as they were before it. */
    static final String TAGS_UPDATE_SNAPSHOT_ATTR = "__FlociElbV2TagsUpdateSnapshot";
    /** Set when an update of a kept listener or rule changed nothing but its tags. */
    static final String ONLY_TAGS_UPDATED_ATTR = "__FlociElbV2OnlyTagsUpdated";
    /** The tag keys the template declared at the last successful provision, which an update removes once dropped. */
    static final String TAG_KEYS_ATTR = "__FlociElbV2TagKeys";
    /** The ARN of an entity a create found under its name instead of making it: its tags are never the stack's. */
    private static final String FOUND_ARN_ATTR = "__FlociElbV2FoundArn";
    /** Prefixes one uses attribute per subnet a load balancer is on, numbered from 1. */
    private static final String USED_SUBNET_ATTR_PREFIX = CfnRollback.USES_ATTR_PREFIX + "Subnet.";
    /**
     * The {@code Targets} the template declared at the last successful provision of a target group, a
     * JSON array of {@code {id, port, availabilityZone}}. An update deregisters only the targets this
     * record names and the template no longer does, so a target registered some other way, by
     * RegisterTargets, an Auto Scaling group or an ECS service, stays registered. A target group
     * provisioned before the record was kept has none: Floci registered nothing for it, so its first
     * update deregisters nothing. The record an update overwrote is kept until the update commits, so
     * a rollback puts it back.
     */
    private static final CreateOnlyInputs DECLARED_TARGETS = new CreateOnlyInputs(
            "__FlociTargetGroupTargets", "__FlociTargetGroupTargetsPrior");
    private static final TypeReference<List<TargetDescription>> TARGET_LIST = new TypeReference<>() { };
    private static final TypeReference<List<String>> CERTIFICATE_LIST = new TypeReference<>() { };
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ElbV2Service elbV2Service;

    @Inject
    public ElbV2CfnProvisioner(ElbV2Service elbV2Service) {
        this.elbV2Service = elbV2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(LOAD_BALANCER, TARGET_GROUP, LISTENER, LISTENER_RULE, LISTENER_CERTIFICATE);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(TARGET_GROUP, Set.of("LoadBalancerArns"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(HEALTH_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(ATTRIBUTES_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(TAGS_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(ONLY_TAGS_UPDATED_ATTR);
        r.getAttributes().remove(CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR);
        switch (r.getResourceType()) {
            case LOAD_BALANCER -> provisionLoadBalancer(r, props, ctx);
            case TARGET_GROUP -> provisionTargetGroup(r, props, ctx, Map.copyOf(r.getAttributes()));
            case LISTENER -> provisionListener(r, props, ctx);
            case LISTENER_RULE -> provisionListenerRule(r, props, ctx);
            case LISTENER_CERTIFICATE -> provisionListenerCertificate(r, props, ctx);
            default -> throw new IllegalStateException("ElbV2CfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /**
     * Each delete tolerates only the not-found code ElbV2Service defines for that type, so an
     * entity already gone is delete-complete, while the service's refusals (ResourceInUse on a
     * target group a listener still forwards to, OperationNotPermitted on a listener's default
     * rule) keep failing the stack delete.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case LOAD_BALANCER -> CfnDeletes.safeDelete("load balancer", physicalId,
                    () -> elbV2Service.deleteLoadBalancer(region, physicalId), "LoadBalancerNotFound");
            case TARGET_GROUP -> CfnDeletes.safeDelete("target group", physicalId,
                    () -> elbV2Service.deleteTargetGroup(region, physicalId), "TargetGroupNotFound");
            case LISTENER -> CfnDeletes.safeDelete("listener", physicalId,
                    () -> elbV2Service.deleteListener(region, physicalId), "ListenerNotFound");
            case LISTENER_RULE -> CfnDeletes.safeDelete("listener rule", physicalId,
                    () -> elbV2Service.deleteRule(region, physicalId), "RuleNotFound");
            default -> { }
        }
    }

    /**
     * A listener certificate resource is removed from its record of what it added, which the id
     * alone does not carry; every other type is deleted by its id.
     */
    @Override
    public void delete(StackResource resource, String region) {
        deleteOwnedBy(resource, resource.getResourceType(), resource.getPhysicalId(), region);
    }

    private void deleteOwnedBy(StackResource resource, String resourceType, String physicalId, String region) {
        if (LISTENER_CERTIFICATE.equals(resourceType)) {
            removeListenerCertificates(resource, physicalId, region);
        } else {
            delete(resourceType, physicalId, region);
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
        if ("UPDATE_COMPLETE".equals(resource.getStatus())) {
            resource.getAttributes().remove(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR);
        }
        clearTargetUpdateRecords(resource);
        return ReplacementCleanup.complete(resource,
                (type, physicalId, region) -> deleteOwnedBy(resource, type, physicalId, region));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR);
        clearTargetUpdateRecords(resource);
        ReplacementCleanup.clear(resource);
    }

    private static void clearTargetUpdateRecords(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(HEALTH_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(ATTRIBUTES_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(TAGS_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(ONLY_TAGS_UPDATED_ATTR);
        resource.getAttributes().remove(CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR);
        DECLARED_TARGETS.clearPrior(resource);
    }

    /**
     * Keeps the snapshot of a target group or listener certificate update whose own undo did not
     * complete. The engine restores the previous resource and reports the rollback failure once; with
     * the snapshot, a ContinueUpdateRollback puts back the registrations or certificates the update
     * started from, instead of finding nothing to undo.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted,
                CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR, HEALTH_UPDATE_SNAPSHOT_ATTR,
                ATTRIBUTES_UPDATE_SNAPSHOT_ATTR, TAGS_UPDATE_SNAPSHOT_ATTR, ONLY_TAGS_UPDATED_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, and a target group's record of its declared
     * targets goes back with it, even when deleting the replacement fails. Without a cleanup record, a
     * load balancer is moved back to the subnets an update took it off, and a target group gets back
     * the registrations and health settings the update changed. A listener certificate resource gets
     * back the certificates the update changed on its listener. A listener or rule without a record
     * was modified in place and gets its tags back. Putting back anything else needs a snapshot this
     * provisioner does not keep, so the engine then reports it as not rolled back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean replaced;
        try {
            replaced = ReplacementCleanup.rollback(resource,
                    (type, physicalId, region) -> deleteOwnedBy(resource, type, physicalId, region));
        } finally {
            DECLARED_TARGETS.restorePrior(resource);
        }
        if (replaced) {
            return true;
        }
        if (LOAD_BALANCER.equals(resource.getResourceType())) {
            return restorePriorLoadBalancer(resource);
        }
        if (TARGET_GROUP.equals(resource.getResourceType())) {
            restorePriorTargetGroup(resource);
            return true;
        }
        if (LISTENER_CERTIFICATE.equals(resource.getResourceType())) {
            restorePriorCertificates(resource);
            return true;
        }
        if (LISTENER.equals(resource.getResourceType()) || LISTENER_RULE.equals(resource.getResourceType())) {
            restorePriorTags(resource);
            return resource.getAttributes().remove(ONLY_TAGS_UPDATED_ATTR) != null;
        }
        return false;
    }

    /** Puts back what an update changed on a kept load balancer: the attributes, the tags and the subnets. */
    private boolean restorePriorLoadBalancer(StackResource resource) {
        restoreAll(() -> restorePriorAttributes(resource), () -> restorePriorTags(resource),
                () -> restorePriorSubnets(resource));
        return true;
    }

    private void restorePriorTargetGroup(StackResource resource) {
        restoreAll(() -> restorePriorAttributes(resource), () -> restorePriorRegistrations(resource),
                () -> restorePriorTags(resource), () -> restorePriorHealth(resource));
    }

    /** Tries every restore, and propagates the first failure once the others have run. */
    private static void restoreAll(Runnable... restores) {
        RuntimeException failure = null;
        for (Runnable restore : restores) {
            try {
                restore.run();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static void recordPriorHealth(StackResource resource, TargetGroup group) {
        ObjectNode saved = MAPPER.valueToTree(group);
        saved.retain("healthCheckProtocol", "healthCheckPort", "healthCheckEnabled", "healthCheckPath",
                "healthCheckIntervalSeconds", "healthCheckTimeoutSeconds", "healthyThresholdCount",
                "unhealthyThresholdCount", "matcher", "grpcMatcher");
        resource.getAttributes().put(HEALTH_UPDATE_SNAPSHOT_ATTR, saved.toString());
    }

    private void restorePriorHealth(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, HEALTH_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return;
        }
        TargetGroup prior = MAPPER.convertValue(saved, TargetGroup.class);
        String arn = resource.getPhysicalId();
        elbV2Service.restoreHealthCheck(AwsArnUtils.parse(arn).region(), arn, prior);
        resource.getAttributes().remove(HEALTH_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Deregisters the targets the update registered and registers again the ones it deregistered or
     * registered over, as they were registered before it: the undo of a provision that failed, and the
     * rollback of one that succeeded when a later resource fails the update. A failed call propagates,
     * so the engine reports its reason, a target group gone since the update included, and the
     * snapshot stays until a put back succeeds.
     */
    private void restorePriorRegistrations(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource,
                CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        List<TargetDescription> added = MAPPER.convertValue(saved.path("added"), TARGET_LIST);
        List<TargetDescription> removed = MAPPER.convertValue(saved.path("removed"), TARGET_LIST);
        if (!added.isEmpty()) {
            elbV2Service.deregisterTargets(region, arn, added);
        }
        if (!removed.isEmpty()) {
            elbV2Service.registerTargets(region, arn, removed);
        }
        resource.getAttributes().remove(CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * A failed move back propagates, so the engine reports its reason rather than an unimplemented
     * rollback, and the snapshot stays until a move back succeeds.
     */
    private boolean restorePriorSubnets(StackResource resource) {
        String prior = resource.getAttributes().get(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR);
        if (prior == null) {
            return true;
        }
        String arn = resource.getPhysicalId();
        List<String> priorSubnets = prior.isEmpty() ? List.of() : List.of(prior.split(","));
        elbV2Service.restoreSubnetSnapshot(AwsArnUtils.parse(arn).region(), arn, priorSubnets);
        recordUsedSubnets(resource, priorSubnets);
        resource.getAttributes().remove(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * The physical id is the ARN, so the name an unnamed load balancer got at create time is read
     * back from the {@code LoadBalancerName} attribute before a new one is generated; the switch
     * generated afresh on every pass and left the previous balancer behind. A name that already
     * exists is reused, which is what makes an unchanged update a no-op. A changed name (create-only)
     * creates the replacement and hands the displaced balancer to the replacement cleanup.
     */
    private void provisionLoadBalancer(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = nameOrPrior(ctx.resolveOptional(props, "Name"), r.getAttributes().get("LoadBalancerName"),
                ctx, r.getLogicalId());
        String scheme = ctx.resolveOptional(props, "Scheme");
        String type = ctx.resolveOptional(props, "Type");
        String ipAddressType = ctx.resolveOptional(props, "IpAddressType");
        List<String> subnets = templateSubnets(props, ctx);
        List<String> securityGroups = ctx.resolveStringList(props, "SecurityGroups");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        LoadBalancer lb;
        List<String> onSubnets;
        boolean created = true;
        try {
            lb = elbV2Service.createLoadBalancer(ctx.region(), name, scheme, type, ipAddressType,
                    subnets, securityGroups, tags);
            onSubnets = subnetIds(lb);
        } catch (AwsException e) {
            if (!"DuplicateLoadBalancerName".equals(e.getErrorCode())) {
                throw e;
            }
            lb = elbV2Service.describeLoadBalancers(ctx.region(), null, List.of(name), null, null).get(0);
            created = false;
            onSubnets = ctx.reusesPriorEntity(lb.getLoadBalancerArn())
                    ? moveToTemplateSubnets(r, lb, subnets, ctx)
                    : subnetIds(lb);
        }

        r.setPhysicalId(lb.getLoadBalancerArn());
        r.getAttributes().put("LoadBalancerArn", lb.getLoadBalancerArn());
        r.getAttributes().put("DNSName", lb.getDnsName());
        r.getAttributes().put("CanonicalHostedZoneID", lb.getCanonicalHostedZoneId());
        r.getAttributes().put("LoadBalancerName", lb.getLoadBalancerName());
        r.getAttributes().put("LoadBalancerFullName", loadBalancerFullName(lb.getLoadBalancerArn()));
        recordUsedSubnets(r, onSubnets);
        String arn = lb.getLoadBalancerArn();
        boolean createdBalancer = created;
        CfnRollback.guarded(r, ctx, created,
                () -> elbV2Service.deleteLoadBalancer(ctx.region(), arn),
                () -> restorePriorLoadBalancer(r),
                () -> {
                    applyDeclaredAttributes(r, props, "LoadBalancerAttributes", ctx, createdBalancer, arn,
                            () -> elbV2Service.describeLoadBalancerAttributes(ctx.region(), arn),
                            changes -> elbV2Service.modifyLoadBalancerAttributes(ctx.region(), arn, changes));
                    reconcileTags(r, ctx, createdBalancer, arn, tags);
                });
    }

    private static List<String> subnetIds(LoadBalancer lb) {
        return lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList();
    }

    /**
     * Records the subnets the balancer is on as uses attributes. EC2 refuses to delete a subnet a
     * load balancer still uses, and once the template no longer names the balancer, as when an
     * update removes it together with a subnet it is on, these are what orders it before them.
     */
    private static void recordUsedSubnets(StackResource r, List<String> subnetIds) {
        r.getAttributes().keySet().removeIf(key -> key.startsWith(USED_SUBNET_ATTR_PREFIX));
        for (int i = 0; i < subnetIds.size(); i++) {
            r.getAttributes().put(USED_SUBNET_ATTR_PREFIX + (i + 1), subnetIds.get(i));
        }
    }

    /**
     * The template's subnets: {@code Subnets}, or else the {@code SubnetId} of each
     * {@code SubnetMappings} entry, the form a Network Load Balancer uses to give a zone an Elastic IP.
     * Both non-empty fails the resource with the error CreateLoadBalancer gives, through
     * {@link ElbV2Service#requestedSubnets}, as the resource allows one or the other; an empty side, such
     * as one an Fn::If drops, does not count. {@code SubnetId} is required in a mapping, so one without it
     * fails the resource before anything is created or moved, with the error the resource schema gives.
     * A blank one counts as a mapping and, with no {@code Subnets}, is passed on as given for ELBv2 to
     * refuse; dropping it would create or move the balancer without it.
     */
    private static List<String> templateSubnets(JsonNode props, ProvisionContext ctx) {
        List<String> subnets = ctx.resolveStringList(props, "Subnets");
        if (props == null || !props.has("SubnetMappings")) {
            return subnets;
        }
        List<String> mapped = new ArrayList<>();
        // A mapping, or its SubnetId, that an Fn::If drops with AWS::NoValue is left out, as on AWS.
        JsonNode mappings = ctx.engine().resolveNodeOmittingNoValue(props.get("SubnetMappings"));
        if (mappings != null && mappings.isArray()) {
            for (int i = 0; i < mappings.size(); i++) {
                String subnetId = ctx.resolveOptional(mappings.get(i), "SubnetId");
                if (subnetId == null) {
                    throw new AwsException("InvalidRequest",
                            "Model validation failed (#/SubnetMappings/" + i + ": required key [SubnetId] not found)", 400);
                }
                mapped.add(subnetId);
            }
        }
        return ElbV2Service.requestedSubnets(subnets, mapped);
    }

    /**
     * {@code Subnets} and {@code SubnetMappings} are not create-only, so an update that keeps the
     * balancer moves it onto the template's subnets in place, as SetSubnets does. That also releases
     * the subnets it leaves, which EC2 refuses to delete while a load balancer still uses them, so the
     * update cleanup can delete a subnet the template dropped or replaced. The prior list is kept for
     * a rollback. Returns the subnets the balancer is on afterwards.
     */
    private List<String> moveToTemplateSubnets(StackResource r, LoadBalancer lb, List<String> subnets,
                                               ProvisionContext ctx) {
        List<String> current = subnetIds(lb);
        if (subnets.isEmpty() || Set.copyOf(subnets).equals(Set.copyOf(current))) {
            return current;
        }
        elbV2Service.setSubnets(ctx.region(), lb.getLoadBalancerArn(), subnets);
        r.getAttributes().put(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR, String.join(",", current));
        return subnets;
    }

    /**
     * {@code Targets} is not create-only, so an update that keeps the group brings its registrations
     * to the template's targets in place (see {@link #reconcileTargets}). When that fails, what it did
     * is undone before the failure propagates ({@link CfnRollback#guarded}): a target group this
     * provision created, on a create or a replacement, is deleted again, and a kept one gets back the
     * registrations and health settings it had.
     */
    private void provisionTargetGroup(StackResource r, JsonNode props, ProvisionContext ctx,
                                      Map<String, String> attributesBefore) {
        String name = nameOrPrior(ctx.resolveOptional(props, "Name"), r.getAttributes().get("TargetGroupName"),
                ctx, r.getLogicalId());
        String protocol = ctx.resolveOptional(props, "Protocol");
        String protocolVersion = ctx.resolveOptional(props, "ProtocolVersion");
        Integer port = ctx.resolveOptionalInt(props, "Port");
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String targetType = ctx.resolveOptional(props, "TargetType");
        String hcProtocol = ctx.resolveOptional(props, "HealthCheckProtocol");
        String hcPort = ctx.resolveOptional(props, "HealthCheckPort");
        Boolean hcEnabled = parseBooleanOrNull(ctx.resolveOptional(props, "HealthCheckEnabled"));
        String hcPath = ctx.resolveOptional(props, "HealthCheckPath");
        Integer hcInterval = ctx.resolveOptionalInt(props, "HealthCheckIntervalSeconds");
        Integer hcTimeout = ctx.resolveOptionalInt(props, "HealthCheckTimeoutSeconds");
        Integer healthyThreshold = ctx.resolveOptionalInt(props, "HealthyThresholdCount");
        Integer unhealthyThreshold = ctx.resolveOptionalInt(props, "UnhealthyThresholdCount");
        JsonNode matcher = props != null && props.hasNonNull("Matcher")
                ? ctx.engine().resolveNode(props.path("Matcher")) : MissingNode.getInstance();
        String httpCode = JsonNodes.asText(matcher.path("HttpCode"), null);
        String grpcCode = JsonNodes.asText(matcher.path("GrpcCode"), null);
        String ipAddressType = ctx.resolveOptional(props, "IpAddressType");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<TargetDescription> targets = declaredTargets(props, ctx);
        // Taken before RegisterTargets fills in the group's port on these targets, so the record
        // keeps them as declared.
        String declaredRecord = MAPPER.valueToTree(targets).toString();

        TargetGroup tg;
        boolean created = true;
        try {
            tg = elbV2Service.createTargetGroup(ctx.region(), name, protocol, protocolVersion, port, vpcId, targetType,
                    hcProtocol, hcPort, hcEnabled, hcPath, hcInterval, hcTimeout,
                    healthyThreshold, unhealthyThreshold, httpCode, grpcCode, ipAddressType, tags);
        } catch (AwsException e) {
            if (!"DuplicateTargetGroupName".equals(e.getErrorCode())) {
                throw e;
            }
            tg = elbV2Service.describeTargetGroups(ctx.region(), null, null, List.of(name)).get(0);
            created = false;
        }

        r.setPhysicalId(tg.getTargetGroupArn());
        r.getAttributes().put("TargetGroupArn", tg.getTargetGroupArn());
        r.getAttributes().put("TargetGroupName", tg.getTargetGroupName());
        r.getAttributes().put("TargetGroupFullName", targetGroupFullName(tg.getTargetGroupArn()));
        // Empty until a listener forwards to the group, as on AWS.
        r.getAttributes().put("LoadBalancerArns", String.join(",", tg.getLoadBalancerArns()));
        TargetGroup group = tg;
        boolean createdGroup = created;
        CfnRollback.guarded(r, ctx, created,
                () -> elbV2Service.deleteTargetGroup(ctx.region(), group.getTargetGroupArn()),
                () -> restorePriorTargetGroup(r),
                () -> {
                    String groupArn = group.getTargetGroupArn();
                    applyDeclaredAttributes(r, props, "TargetGroupAttributes", ctx, createdGroup, groupArn,
                            () -> elbV2Service.describeTargetGroupAttributes(ctx.region(), groupArn),
                            changes -> elbV2Service.modifyTargetGroupAttributes(ctx.region(), groupArn, changes));
                    if (ctx.reusesPriorEntity(group.getTargetGroupArn())
                            && (hcProtocol != null || hcPort != null || hcEnabled != null || hcPath != null
                            || hcInterval != null || hcTimeout != null || healthyThreshold != null
                            || unhealthyThreshold != null || httpCode != null || grpcCode != null)) {
                        recordPriorHealth(r, group);
                        elbV2Service.modifyTargetGroup(ctx.region(), group.getTargetGroupArn(),
                                hcProtocol, hcPort, hcEnabled, hcPath, hcInterval, hcTimeout,
                                healthyThreshold, unhealthyThreshold, httpCode, grpcCode);
                    }
                    reconcileTargets(r, group, targets, ctx);
                    reconcileTags(r, ctx, createdGroup, groupArn, tags);
                });
        DECLARED_TARGETS.record(r, ctx, attributesBefore, declaredRecord);
    }

    /**
     * Applies a template's attributes to an entity this stack created or already owns, as AWS does:
     * an attribute the template does not list keeps the value it has. An entity that only shares the
     * name of another stack's is left alone. What the call changed is kept as a snapshot, so a failed
     * update can restore it.
     */
    private void applyDeclaredAttributes(StackResource r, JsonNode props, String property, ProvisionContext ctx,
                                         boolean created, String arn, Supplier<Map<String, String>> describe,
                                         Consumer<Map<String, String>> modify) {
        if (!created && !ctx.reusesPriorEntity(arn)) {
            return;
        }
        Map<String, String> declared = declaredAttributes(props, property, ctx);
        if (declared.isEmpty()) {
            return;
        }
        Map<String, String> current = describe.get();
        ObjectNode snapshot = MAPPER.createObjectNode();
        for (String key : declared.keySet()) {
            if (current.containsKey(key)) {
                snapshot.put(key, current.get(key));
            }
        }
        r.getAttributes().put(ATTRIBUTES_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        modify.accept(declared);
    }

    /**
     * Puts back the attribute values an update changed on a load balancer or target group. A failed
     * call propagates, so the engine reports its reason, and the snapshot stays until a put back
     * succeeds.
     */
    private void restorePriorAttributes(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, ATTRIBUTES_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return;
        }
        Map<String, String> prior = new LinkedHashMap<>();
        saved.properties().forEach(entry -> prior.put(entry.getKey(), entry.getValue().asString()));
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        if (!prior.isEmpty()) {
            if (LOAD_BALANCER.equals(resource.getResourceType())) {
                elbV2Service.modifyLoadBalancerAttributes(region, arn, prior);
            } else {
                elbV2Service.restoreTargetGroupAttributes(region, arn, prior);
            }
        }
        resource.getAttributes().remove(ATTRIBUTES_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Brings the tags of a resource an update kept to the template's, leaving one added outside the stack.
     * A created one already has them, and one the stack found under its name keeps its own.
     */
    private void reconcileTags(StackResource r, ProvisionContext ctx, boolean created, String arn,
                               Map<String, String> desired) {
        if (!created) {
            if (!ctx.reusesPriorEntity(arn)) {
                r.getAttributes().put(FOUND_ARN_ATTR, arn);
            }
            if (arn.equals(r.getAttributes().get(FOUND_ARN_ATTR))) {
                return;
            }
            Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            ObjectNode snapshot = MAPPER.createObjectNode();
            Ec2Tags.snapshotOwned(snapshot, owned, desired, elbV2Service.describeTags(List.of(arn)).get(arn),
                    r.getAttributes().get(TAG_KEYS_ATTR));
            r.getAttributes().put(TAGS_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            writeTags(arn, owned, desired);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desired);
    }

    private void restorePriorTags(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, TAGS_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        writeTags(resource.getPhysicalId(), Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(TAGS_UPDATE_SNAPSHOT_ATTR);
    }

    private void writeTags(String arn, Set<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> elbV2Service.removeTags(List.of(arn), dropped),
                added -> elbV2Service.addTags(List.of(arn), added));
    }

    /**
     * A template's {@code LoadBalancerAttributes} or {@code TargetGroupAttributes}: key and value
     * pairs that ModifyLoadBalancerAttributes and ModifyTargetGroupAttributes take. A member that
     * an Fn::If drops with AWS::NoValue, or one without a key or without a value, is left out.
     */
    private static Map<String, String> declaredAttributes(JsonNode props, String property, ProvisionContext ctx) {
        Map<String, String> attributes = new LinkedHashMap<>();
        if (props == null || !props.has(property)) {
            return attributes;
        }
        JsonNode declared = ctx.engine().resolveNodeOmittingNoValue(props.get(property));
        if (declared == null || !declared.isArray()) {
            return attributes;
        }
        for (JsonNode attribute : declared) {
            String key = ctx.resolveOptional(attribute, "Key");
            String value = ctx.resolveOptional(attribute, "Value");
            if (key != null && value != null) {
                attributes.put(key, value);
            }
        }
        return attributes;
    }

    /**
     * The template's {@code Targets}. An Fn::If that drops a target, or a member of one, with
     * AWS::NoValue leaves it out. {@code Id} is required in a target, so one without it fails the
     * resource before anything is created or registered, with the error the resource schema gives.
     */
    private static List<TargetDescription> declaredTargets(JsonNode props, ProvisionContext ctx) {
        List<TargetDescription> targets = new ArrayList<>();
        if (props == null || !props.has("Targets")) {
            return targets;
        }
        JsonNode declared = ctx.engine().resolveNodeOmittingNoValue(props.get("Targets"));
        if (declared == null || !declared.isArray()) {
            return targets;
        }
        for (int i = 0; i < declared.size(); i++) {
            JsonNode item = declared.get(i);
            String id = ctx.resolveOptional(item, "Id");
            if (id == null) {
                throw new AwsException("InvalidRequest",
                        "Model validation failed (#/Targets/" + i + ": required key [Id] not found)", 400);
            }
            TargetDescription target = new TargetDescription();
            target.setId(id);
            target.setPort(ctx.resolveOptionalInt(item, "Port"));
            target.setAvailabilityZone(ctx.resolveOptional(item, "AvailabilityZone"));
            targets.add(target);
        }
        return targets;
    }

    /**
     * Brings the group's registrations to {@code targets}: registers each target that is not
     * registered as declared, then deregisters the registered targets the last template declared and
     * this one does not (see {@link #DECLARED_TARGETS}). A target is its Id and the port it receives
     * traffic on, the group's when it names none, which is how RegisterTargets and DeregisterTargets
     * tell registrations apart. RegisterTargets checks every target before registering any, so a
     * refused target leaves the group as it was, and the deregistration, of targets that passed those
     * checks when they were registered, comes last. An update that keeps the group saves what it
     * changed once RegisterTargets has taken the targets, before the deregistration, and
     * {@link #restorePriorRegistrations} puts it back from that. A refused target is not in it: the
     * save comes after RegisterTargets has accepted every target, so the way back never names a
     * target that was never registered.
     */
    private void reconcileTargets(StackResource r, TargetGroup tg, List<TargetDescription> targets,
                                  ProvisionContext ctx) {
        String arn = tg.getTargetGroupArn();
        boolean kept = ctx.reusesPriorEntity(arn);
        List<TargetDescription> recorded = kept ? recordedTargets(r) : List.of();
        List<TargetDescription> registered = List.copyOf(tg.getTargets());
        List<TargetDescription> register = targets.stream()
                .filter(target -> registered.stream().noneMatch(existing ->
                        ElbV2HealthChecker.sameTarget(existing, target, tg)
                                && Objects.equals(existing.getAvailabilityZone(), target.getAvailabilityZone())))
                .toList();
        List<TargetDescription> deregister = registered.stream()
                .filter(existing -> containsTarget(recorded, existing, tg) && !containsTarget(targets, existing, tg))
                .toList();
        if (register.isEmpty() && deregister.isEmpty()) {
            return;
        }
        if (!register.isEmpty()) {
            elbV2Service.registerTargets(ctx.region(), arn, register);
        }
        if (kept) {
            List<TargetDescription> removed = new ArrayList<>(deregister);
            registered.stream().filter(existing -> containsTarget(register, existing, tg)).forEach(removed::add);
            ObjectNode saved = MAPPER.createObjectNode();
            saved.set("added", MAPPER.valueToTree(register.stream()
                    .filter(target -> !containsTarget(registered, target, tg)).toList()));
            saved.set("removed", MAPPER.valueToTree(removed));
            r.getAttributes().put(CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR, saved.toString());
        }
        if (!deregister.isEmpty()) {
            elbV2Service.deregisterTargets(ctx.region(), arn, deregister);
        }
    }

    private static List<TargetDescription> recordedTargets(StackResource r) {
        String recorded = DECLARED_TARGETS.read(r.getAttributes());
        if (recorded == null) {
            return List.of();
        }
        try {
            return MAPPER.readValue(recorded, TARGET_LIST);
        } catch (JacksonException e) {
            LOG.warnv("Ignoring unreadable Targets record on {0} ({1}): {2}", r.getLogicalId(), e.getMessage(),
                    recorded);
            return List.of();
        }
    }

    private static boolean containsTarget(List<TargetDescription> targets, TargetDescription target, TargetGroup tg) {
        return targets.stream().anyMatch(candidate -> ElbV2HealthChecker.sameTarget(candidate, target, tg));
    }

    /**
     * LoadBalancerArn is create-only: an update that keeps it modifies the listener the stack
     * already owns, one that moves the listener to another balancer creates a replacement and the
     * displaced listener is deleted once the stack update commits.
     */
    private void provisionListener(StackResource r, JsonNode props, ProvisionContext ctx) {
        String lbArn = ctx.resolveOptional(props, "LoadBalancerArn");
        Listener prior = ctx.isUpdate() ? priorListener(ctx) : null;
        String effectiveLbArn = lbArn != null ? lbArn : prior != null ? prior.getLoadBalancerArn() : null;
        LoadBalancer lb = effectiveLbArn == null ? null
                : elbV2Service.describeLoadBalancers(ctx.region(), List.of(effectiveLbArn),
                null, null, null).getFirst();
        boolean gateway = lb != null && "gateway".equals(lb.getType());
        String protocol = gateway ? ctx.resolveOptional(props, "Protocol")
                : ctx.resolveOrDefault(props, "Protocol", "HTTP");
        Integer port = gateway ? ctx.resolveOptionalInt(props, "Port")
                : Integer.valueOf(parseInt(ctx.resolveOptional(props, "Port"), "Port", 80));
        String sslPolicy = ctx.resolveOptional(props, "SslPolicy");
        List<String> certificates = parseCertificates(props, ctx);
        List<Action> defaultActions = parseActions(props != null ? props.get("DefaultActions") : null, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        Listener listener;
        boolean kept = prior != null && (lbArn == null || lbArn.equals(prior.getLoadBalancerArn()));
        if (kept) {
            JsonNode before = MAPPER.valueToTree(prior);
            listener = elbV2Service.modifyListener(ctx.region(), ctx.priorPhysicalId(), protocol, port, sslPolicy,
                    certificates, defaultActions, null);
            recordWhetherOnlyTagsChange(r, before, listener);
        } else {
            listener = elbV2Service.createListener(ctx.region(), lbArn, protocol, port, sslPolicy, certificates,
                    defaultActions, null, tags);
        }

        r.setPhysicalId(listener.getListenerArn());
        r.getAttributes().put("ListenerArn", listener.getListenerArn());
        reconcileTags(r, ctx, !kept, listener.getListenerArn(), tags);
    }

    private static void recordWhetherOnlyTagsChange(StackResource r, JsonNode before, Object modified) {
        if (before.equals(MAPPER.valueToTree(modified))) {
            r.getAttributes().put(ONLY_TAGS_UPDATED_ATTR, "true");
        }
    }

    /**
     * ListenerArn is create-only: an update that keeps it modifies the rule the stack already owns,
     * one that moves the rule to another listener creates a replacement and the displaced rule is
     * deleted once the stack update commits.
     */
    private void provisionListenerRule(StackResource r, JsonNode props, ProvisionContext ctx) {
        String listenerArn = ctx.resolveOptional(props, "ListenerArn");
        int priority = parseInt(ctx.resolveOptional(props, "Priority"), "Priority", 1);
        List<RuleCondition> conditions = parseRuleConditions(props != null ? props.get("Conditions") : null, ctx);
        List<Action> actions = parseActions(props != null ? props.get("Actions") : null, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        Rule rule;
        Rule prior = ctx.isUpdate() ? priorRule(ctx) : null;
        boolean kept = prior != null && (listenerArn == null || listenerArn.equals(prior.getListenerArn()));
        if (kept) {
            JsonNode before = MAPPER.valueToTree(prior);
            rule = elbV2Service.modifyRule(ctx.region(), ctx.priorPhysicalId(), conditions, actions);
            recordWhetherOnlyTagsChange(r, before, rule);
        } else {
            rule = elbV2Service.createRule(ctx.region(), listenerArn, conditions, priority, actions, tags);
        }

        r.setPhysicalId(rule.getRuleArn());
        r.getAttributes().put("RuleArn", rule.getRuleArn());
        r.getAttributes().put("IsDefault", String.valueOf(rule.isDefault()));
        reconcileTags(r, ctx, !kept, rule.getRuleArn(), tags);
    }

    /**
     * Adds the template's certificates to the listener's certificate list, which is how a listener
     * gets certificates beyond its default one. The physical id is {@code <ListenerArn>|<suffix>},
     * CloudFormation publishing no format for it. Certificates updates in place, see
     * {@link #changeListenerCertificates}. ListenerArn is create-only: moving the resource to another
     * listener adds the certificates there under a new physical id, and the ones it added to the
     * displaced listener are removed once the stack update commits.
     *
     * <p>The record kept per physical id holds the stack's Region, the certificates the template
     * declares, and the ones the resource added: a certificate the listener's list already held when
     * it was declared was not added by the resource, so neither its removal from the template nor the
     * resource's delete takes it off the listener.
     */
    private void provisionListenerCertificate(StackResource r, JsonNode props, ProvisionContext ctx) {
        String listenerArn = ctx.resolveOptional(props, "ListenerArn");
        if (listenerArn == null || listenerArn.isBlank()) {
            throw new AwsException("ValidationError", LISTENER_CERTIFICATE + " requires ListenerArn", 400);
        }
        List<String> certificates = List.copyOf(new LinkedHashSet<>(parseCertificates(props, ctx)));
        if (certificates.isEmpty()) {
            throw new AwsException("ValidationError", LISTENER_CERTIFICATE + " requires Certificates", 400);
        }
        String region = ctx.region();
        ObjectNode records = certificateRecords(r.getAttributes());
        String prior = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        JsonNode priorRecord = prior == null ? null : records.get(prior);
        boolean kept = priorRecord != null && listenerArn.equals(certificateListener(prior));
        List<String> held = heldCertificates(region, listenerArn);
        List<String> added;
        if (kept) {
            r.setPhysicalId(prior);
            List<String> previous = certificateList(priorRecord.path("declared"));
            List<String> previouslyAdded = certificateList(priorRecord.path("added"));
            List<String> add = certificates.stream().filter(arn -> !previous.contains(arn)).toList();
            List<String> remove = droppedAndAdded(previous, certificates, previouslyAdded);
            List<String> newlyAdded = add.stream().filter(arn -> !held.contains(arn)).toList();
            List<String> nextAdded = new ArrayList<>(previouslyAdded);
            nextAdded.removeAll(remove);
            nextAdded.addAll(newlyAdded);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> restorePriorCertificates(r),
                    () -> changeListenerCertificates(r, region, listenerArn, add, remove, newlyAdded, priorRecord));
            added = nextAdded;
        } else {
            elbV2Service.addListenerCertificates(region, listenerArn, certificates);
            r.setPhysicalId(listenerArn + "|" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
            added = certificates.stream().filter(arn -> !held.contains(arn)).toList();
        }
        records.set(r.getPhysicalId(), certificateRecord(region, certificates, added));
        writeCertificateRecords(r, records);
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    /** The certificates {@code previous} declared, {@code declared} no longer does, and the resource added. */
    private static List<String> droppedAndAdded(List<String> previous, List<String> declared, List<String> added) {
        return previous.stream().filter(arn -> !declared.contains(arn) && added.contains(arn)).toList();
    }

    /** The listener's certificate list, the default certificate aside. */
    private List<String> heldCertificates(String region, String listenerArn) {
        return elbV2Service.describeListenerCertificates(region, listenerArn).stream()
                .filter(certificate -> !certificate.isDefault())
                .map(ListenerCertificate::certificateArn)
                .toList();
    }

    /**
     * Adds the certificates the template declares and the resource did not, then removes the ones the
     * resource added that the template no longer declares. AddListenerCertificates checks every
     * certificate before adding any, so a refused one leaves the listener as it was. Once it has taken
     * them, what the update changed is saved before the removal, with the record it started from, and
     * {@link #restorePriorCertificates} puts it back from that.
     */
    private void changeListenerCertificates(StackResource r, String region, String listenerArn, List<String> add,
                                            List<String> remove, List<String> newlyAdded, JsonNode priorRecord) {
        if (add.isEmpty() && remove.isEmpty()) {
            return;
        }
        if (!add.isEmpty()) {
            elbV2Service.addListenerCertificates(region, listenerArn, add);
        }
        ObjectNode saved = MAPPER.createObjectNode();
        saved.set("added", MAPPER.valueToTree(newlyAdded));
        saved.set("removed", MAPPER.valueToTree(remove));
        saved.set("prior", priorRecord.deepCopy());
        r.getAttributes().put(CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR, saved.toString());
        if (!remove.isEmpty()) {
            elbV2Service.removeListenerCertificates(region, listenerArn, remove);
        }
    }

    /**
     * Removes the certificates the update added and adds back the ones it removed, in the Region the
     * resource was provisioned in, and the resource's record is the one it had before again. A failed
     * call propagates, so the engine reports its reason, and the snapshot stays until a put back
     * succeeds.
     */
    private void restorePriorCertificates(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR);
        String listenerArn = certificateListener(resource.getPhysicalId());
        if (saved == null || listenerArn == null) {
            return;
        }
        JsonNode prior = saved.path("prior");
        String region = recordRegion(prior, listenerArn, null);
        List<String> added = certificateList(saved.path("added"));
        List<String> removed = certificateList(saved.path("removed"));
        if (!added.isEmpty()) {
            elbV2Service.removeListenerCertificates(region, listenerArn, added);
        }
        if (!removed.isEmpty()) {
            elbV2Service.addListenerCertificates(region, listenerArn, removed);
        }
        ObjectNode records = certificateRecords(resource.getAttributes());
        records.set(resource.getPhysicalId(), prior.deepCopy());
        writeCertificateRecords(resource, records);
        resource.getAttributes().remove(CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Removes from its listener the certificates {@code physicalId} added, in the Region it was
     * provisioned in, and drops its record. A listener already gone took them with it; an id with no
     * record names nothing this stack added.
     */
    private void removeListenerCertificates(StackResource resource, String physicalId, String region) {
        String listenerArn = physicalId == null ? null : certificateListener(physicalId);
        if (listenerArn == null) {
            return;
        }
        ObjectNode records = certificateRecords(resource.getAttributes());
        JsonNode record = records.get(physicalId);
        List<String> added = record == null ? List.of() : certificateList(record.path("added"));
        if (!added.isEmpty()) {
            String recordedRegion = recordRegion(record, listenerArn, region);
            CfnDeletes.safeDelete("listener certificates", physicalId,
                    () -> elbV2Service.removeListenerCertificates(recordedRegion, listenerArn, added),
                    "ListenerNotFound");
        }
        records.remove(physicalId);
        writeCertificateRecords(resource, records);
    }

    /** The listener a listener certificate physical id names, or null when the id is no such id. */
    private static String certificateListener(String physicalId) {
        int bar = physicalId.indexOf('|');
        if (bar <= 0) {
            return null;
        }
        String listenerArn = physicalId.substring(0, bar);
        return AwsArnUtils.isArn(listenerArn) ? listenerArn : null;
    }

    /** The Region a record was provisioned in, else {@code fallback}, else the listener ARN's. */
    private static String recordRegion(JsonNode record, String listenerArn, String fallback) {
        String recorded = record == null ? null : JsonNodes.asText(record.path("region"), null);
        if (recorded != null) {
            return recorded;
        }
        return fallback != null ? fallback : AwsArnUtils.parse(listenerArn).region();
    }

    private static ObjectNode certificateRecord(String region, List<String> declared, List<String> added) {
        ObjectNode record = MAPPER.createObjectNode();
        record.put("region", region);
        record.set("declared", MAPPER.valueToTree(declared));
        record.set("added", MAPPER.valueToTree(added));
        return record;
    }

    private static List<String> certificateList(JsonNode node) {
        return node.isArray() ? MAPPER.convertValue(node, CERTIFICATE_LIST) : List.of();
    }

    private static ObjectNode certificateRecords(Map<String, String> attributes) {
        String recorded = attributes.get(LISTENER_CERTIFICATES_ATTR);
        if (recorded == null) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(recorded);
            return parsed.isObject() ? (ObjectNode) parsed : MAPPER.createObjectNode();
        } catch (JacksonException e) {
            LOG.warnv("Ignoring unreadable listener certificates record ({0}): {1}", e.getMessage(), recorded);
            return MAPPER.createObjectNode();
        }
    }

    private static void writeCertificateRecords(StackResource r, ObjectNode records) {
        if (records.isEmpty()) {
            r.getAttributes().remove(LISTENER_CERTIFICATES_ATTR);
        } else {
            r.getAttributes().put(LISTENER_CERTIFICATES_ATTR, records.toString());
        }
    }

    /** The listener the stack points at, or null when it was removed out of band (then create). */
    private Listener priorListener(ProvisionContext ctx) {
        return CfnLookups.findOrNull("listener", ctx.priorPhysicalId(),
                () -> elbV2Service.describeListeners(ctx.region(), null, List.of(ctx.priorPhysicalId()))
                        .stream().findFirst().orElse(null),
                "ListenerNotFound");
    }

    private Rule priorRule(ProvisionContext ctx) {
        return CfnLookups.findOrNull("listener rule", ctx.priorPhysicalId(),
                () -> elbV2Service.describeRules(ctx.region(), null, List.of(ctx.priorPhysicalId()))
                        .stream().findFirst().orElse(null),
                "RuleNotFound");
    }

    private static String nameOrPrior(String declared, String prior, ProvisionContext ctx, String logicalId) {
        if (declared != null && !declared.isBlank()) {
            return declared;
        }
        if (prior != null && !prior.isBlank()) {
            return prior;
        }
        return generateElbName(ctx.stackName(), logicalId);
    }

    /** ELBv2 names: at most 32 characters of {@code [A-Za-z0-9-]}, no leading or trailing hyphen. */
    private static String generateElbName(String stackName, String logicalId) {
        String base = (stackName + "-" + logicalId).replaceAll("[^A-Za-z0-9-]", "");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        int maxBase = 32 - 1 - suffix.length();
        if (base.length() > maxBase) {
            base = base.substring(0, maxBase);
        }
        base = base.replaceAll("-+$", "");
        if (base.isEmpty()) {
            base = "elb";
        }
        return base + "-" + suffix;
    }

    /** The ARN resource is {@code loadbalancer/<type>/<name>/<id>}; the full name drops the prefix. */
    private static String loadBalancerFullName(String lbArn) {
        String resource = AwsArnUtils.parse(lbArn).resource();
        String prefix = "loadbalancer/";
        return resource.startsWith(prefix) ? resource.substring(prefix.length()) : resource;
    }

    /** The target group full name keeps its prefix: {@code targetgroup/<name>/<id>}. */
    private static String targetGroupFullName(String tgArn) {
        return AwsArnUtils.parse(tgArn).resource();
    }

    private static List<String> parseCertificates(JsonNode props, ProvisionContext ctx) {
        List<String> result = new ArrayList<>();
        if (props == null || !props.has("Certificates") || props.get("Certificates").isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("Certificates"));
        if (resolved.isArray()) {
            for (JsonNode c : resolved) {
                if (c.hasNonNull("CertificateArn")) {
                    result.add(JsonNodes.asText(c.path("CertificateArn")));
                }
            }
        }
        return result;
    }

    private static List<Action> parseActions(JsonNode node, ProvisionContext ctx) {
        List<Action> result = new ArrayList<>();
        if (node == null || node.isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (!resolved.isArray()) {
            return result;
        }
        for (JsonNode item : resolved) {
            Action action = new Action();
            action.setType(textOrNull(item, "Type"));
            if (item.hasNonNull("Order")) {
                action.setOrder(JsonNodes.asInt(item.path("Order"), 0));
            }
            if (item.hasNonNull("TargetGroupArn")) {
                action.setTargetGroupArn(JsonNodes.asText(item.path("TargetGroupArn")));
            }
            JsonNode forward = item.path("ForwardConfig");
            if (forward.isObject()) {
                JsonNode tgs = forward.path("TargetGroups");
                if (tgs.isArray()) {
                    List<Action.TargetGroupTuple> tuples = new ArrayList<>();
                    for (JsonNode t : tgs) {
                        Action.TargetGroupTuple tuple = new Action.TargetGroupTuple();
                        if (t.hasNonNull("TargetGroupArn")) {
                            tuple.setTargetGroupArn(JsonNodes.asText(t.path("TargetGroupArn")));
                        }
                        if (t.hasNonNull("Weight")) {
                            tuple.setWeight(JsonNodes.asInt(t.path("Weight"), 0));
                        }
                        tuples.add(tuple);
                    }
                    action.setTargetGroups(tuples);
                }
                JsonNode stickiness = forward.path("TargetGroupStickinessConfig");
                if (stickiness.isObject()) {
                    if (stickiness.hasNonNull("Enabled")) {
                        action.setStickinessEnabled(JsonNodes.asBoolean(stickiness.path("Enabled"), false));
                    }
                    if (stickiness.hasNonNull("DurationSeconds")) {
                        action.setStickinessDurationSeconds(JsonNodes.asInt(stickiness.path("DurationSeconds"), 0));
                    }
                }
            }
            JsonNode redirect = item.path("RedirectConfig");
            if (redirect.isObject()) {
                action.setRedirectProtocol(textOrNull(redirect, "Protocol"));
                action.setRedirectPort(textOrNull(redirect, "Port"));
                action.setRedirectHost(textOrNull(redirect, "Host"));
                action.setRedirectPath(textOrNull(redirect, "Path"));
                action.setRedirectQuery(textOrNull(redirect, "Query"));
                action.setRedirectStatusCode(textOrNull(redirect, "StatusCode"));
            }
            JsonNode fixed = item.path("FixedResponseConfig");
            if (fixed.isObject()) {
                action.setFixedResponseStatusCode(textOrNull(fixed, "StatusCode"));
                action.setFixedResponseContentType(textOrNull(fixed, "ContentType"));
                action.setFixedResponseMessageBody(textOrNull(fixed, "MessageBody"));
            }
            result.add(action);
        }
        return result;
    }

    private static List<RuleCondition> parseRuleConditions(JsonNode node, ProvisionContext ctx) {
        List<RuleCondition> result = new ArrayList<>();
        if (node == null || node.isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (!resolved.isArray()) {
            return result;
        }
        for (JsonNode item : resolved) {
            RuleCondition condition = new RuleCondition();
            condition.setField(textOrNull(item, "Field"));
            if (item.path("Values").isArray()) {
                condition.setValues(toStringList(item.path("Values")));
            }
            JsonNode pathCfg = item.path("PathPatternConfig");
            if (pathCfg.path("Values").isArray()) {
                condition.setPathPatternValues(toStringList(pathCfg.path("Values")));
            }
            if (pathCfg.path("RegexValues").isArray()) {
                condition.setPathPatternRegexValues(toStringList(pathCfg.path("RegexValues")));
            }
            JsonNode hostCfg = item.path("HostHeaderConfig");
            if (hostCfg.path("Values").isArray()) {
                condition.setHostHeaderValues(toStringList(hostCfg.path("Values")));
            }
            JsonNode httpHeaderCfg = item.path("HttpHeaderConfig");
            if (httpHeaderCfg.isObject()) {
                condition.setHttpHeaderName(textOrNull(httpHeaderCfg, "HttpHeaderName"));
                if (httpHeaderCfg.path("Values").isArray()) {
                    condition.setHttpHeaderValues(toStringList(httpHeaderCfg.path("Values")));
                }
            }
            JsonNode methodCfg = item.path("HttpRequestMethodConfig");
            if (methodCfg.path("Values").isArray()) {
                condition.setHttpMethodValues(toStringList(methodCfg.path("Values")));
            }
            JsonNode sourceIpCfg = item.path("SourceIpConfig");
            if (sourceIpCfg.path("Values").isArray()) {
                condition.setSourceIpValues(toStringList(sourceIpCfg.path("Values")));
            }
            JsonNode queryCfg = item.path("QueryStringConfig");
            if (queryCfg.path("Values").isArray()) {
                List<RuleCondition.QueryStringPair> pairs = new ArrayList<>();
                for (JsonNode q : queryCfg.path("Values")) {
                    RuleCondition.QueryStringPair pair = new RuleCondition.QueryStringPair();
                    pair.setKey(textOrNull(q, "Key"));
                    pair.setValue(textOrNull(q, "Value"));
                    pairs.add(pair);
                }
                condition.setQueryStringValues(pairs);
            }
            result.add(condition);
        }
        PathPatternRegexValues.validateConditions(result);
        return result;
    }

    /** An absent value takes the default; anything present has to be an integer. */
    private static int parseInt(String value, String property, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw notAnInteger(property);
        }
    }

    private static AwsException notAnInteger(String property) {
        return new AwsException("ValidationError", "Value of property " + property + " must be an integer.", 400);
    }

    private static Boolean parseBooleanOrNull(String value) {
        return value == null || value.isBlank() ? null : Boolean.valueOf(value);
    }

    private static String textOrNull(JsonNode node, String field) {
        return node != null && node.hasNonNull(field) ? JsonNodes.asText(node.path(field)) : null;
    }

    private static List<String> toStringList(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(v -> result.add(JsonNodes.asText(v)));
        }
        return result;
    }
}
