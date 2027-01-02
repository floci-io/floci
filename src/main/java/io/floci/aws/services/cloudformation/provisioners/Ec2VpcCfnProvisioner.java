package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * CloudFormation provisioning for {@code AWS::EC2::VPC}.
 *
 * <p>Property and attribute contract follows
 * https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/aws-resource-ec2-vpc.html:
 * {@code CidrBlock} is create-only and a change replaces the VPC; {@code InstanceTenancy} is
 * applied in place only for the {@code dedicated} to {@code default} direction AWS allows, any
 * other change replaces; {@code EnableDnsSupport}, {@code EnableDnsHostnames} and {@code Tags} are
 * applied in place on every provision. {@code Ref} is the VPC id; {@code Fn::GetAtt} exposes
 * VpcId, CidrBlock, CidrBlockAssociations, DefaultNetworkAcl, DefaultSecurityGroup and
 * Ipv6CidrBlocks. List-valued attributes are comma-joined like the other provisioners' lists.
 *
 * <p>Tags are reconciled to the template's {@code Tags} the way {@link Ec2Tags} does for the
 * instance and security-group provisioners: a key the last deployment wrote that the template
 * dropped is deleted, and a tag added outside the stack is kept, as on AWS. Stack-level
 * tags and the {@code aws:cloudformation:*} system tags are not applied here, matching every other
 * EC2 provisioner in this package.
 *
 * <p>A replacement leaves the displaced VPC to the {@link ReplacementCleanup} record: it is deleted
 * once the update commits, or the resource is pointed back at it when a later resource fails the
 * update and it rolls back. An in-place change to a reused VPC is snapshotted before it is written
 * (tenancy, the DNS attributes and the tag keys it touches), so the same rollback puts them back; a
 * provision that fails mid-way restores its own snapshot before the failure propagates. The stack
 * delete removes the VPC; it tolerates only {@code InvalidVpcID.NotFound}, so a VPC that still has
 * dependents outside the stack fails the delete with {@code DependencyViolation}, as on AWS.
 */
@ApplicationScoped
public class Ec2VpcCfnProvisioner implements CfnResourceProvisioner {

    private static final String DEFAULT_TENANCY = "default";
    private static final String DEDICATED_TENANCY = "dedicated";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /**
     * What an in-place update changed on a reused VPC, recorded before the change so a stack
     * rollback can put it back, or, for a replacement, the tag-key record it replaced. Internal,
     * like the other {@code __Floci} attributes.
     */
    static final String IN_PLACE_PRIOR_ATTR = "__FlociEc2VpcPrior";
    /** The tag keys the last deployment wrote, as {@link Ec2Tags#recordKeys} records them. */
    static final String TAG_KEYS_ATTR = "__FlociEc2VpcTagKeys";

    private final Ec2Service ec2Service;

    @Inject
    public Ec2VpcCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::EC2::VPC");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String cidr = ctx.resolveOptional(props, "CidrBlock");
        String tenancy = ctx.resolveOptional(props, "InstanceTenancy");
        String desiredTenancy = tenancy == null || tenancy.isBlank() ? DEFAULT_TENANCY : tenancy;
        // AWS defaults for a non-default VPC: DnsSupport on, DnsHostnames off. A template that
        // omits the property (or resolves it to AWS::NoValue, which the engine renders blank) gets
        // the default, as CloudFormation applies it on every update too. Every property resolves
        // before the VPC exists, so a resolution failure cannot leave a VPC outside the guard.
        boolean dnsSupport = Boolean.parseBoolean(ctx.resolveOrDefault(props, "EnableDnsSupport", "true"));
        boolean dnsHostnames = Boolean.parseBoolean(ctx.resolveOrDefault(props, "EnableDnsHostnames", "false"));
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        Vpc reconciled = existingVpcToReconcile(ctx.isUpdate() ? ctx.priorPhysicalId() : null, cidr, desiredTenancy, region);
        boolean reused = reconciled != null;
        // Only the keys the last deployment wrote are the stack's to remove; a new VPC has no tags.
        String priorTagKeys = r.getAttributes().get(TAG_KEYS_ATTR);
        Set<String> ownedTags = reused ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        Vpc vpc = reused ? reconciled : ec2Service.createVpc(region, cidr, false, false, desiredTenancy);
        String vpcId = vpc.getVpcId();
        r.setPhysicalId(vpcId);
        r.getAttributes().put("VpcId", vpcId);

        CfnRollback.guarded(r, ctx, !reused, () -> ec2Service.deleteVpc(region, vpcId), () -> undoInPlace(r), () -> {
            if (reused) {
                snapshotInPlace(r, vpc, desiredTenancy, dnsSupport, dnsHostnames, ownedTags, desiredTags,
                        priorTagKeys, region);
            }
            if (reused && isDedicatedToDefault(vpc, desiredTenancy)) {
                ec2Service.modifyVpcTenancy(region, vpcId, desiredTenancy);
            }
            ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsSupport", String.valueOf(dnsSupport));
            ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsHostnames", String.valueOf(dnsHostnames));
            Ec2Tags.reconcileOwned(ec2Service, region, vpcId, ownedTags, desiredTags);
        });
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
        if (!reused && ctx.isUpdate()) {
            // A replacement's rollback names the prior VPC again with its public attributes; the
            // tag-key record it owns goes back from here.
            ObjectNode replaced = MAPPER.createObjectNode();
            replaced.put("replaced", true);
            replaced.put("tagKeys", priorTagKeys);
            r.getAttributes().put(IN_PLACE_PRIOR_ATTR, replaced.toString());
        }

        if (vpc.getCidrBlock() != null) {
            r.getAttributes().put("CidrBlock", vpc.getCidrBlock());
        }
        r.getAttributes().put("CidrBlockAssociations", cidrBlockAssociations(vpc));
        r.getAttributes().put("Ipv6CidrBlocks", ipv6CidrBlocks(vpc));
        // Fn::GetAtt DefaultSecurityGroup: CDK's Custom::VpcRestrictDefaultSG handler
        // depends on it resolving to the VPC's default security group id.
        ec2Service.describeSecurityGroups(region, List.of(), List.of("default"), Map.of()).stream()
                .filter(sg -> vpcId.equals(sg.getVpcId()))
                .findFirst()
                .ifPresent(sg -> r.getAttributes().put("DefaultSecurityGroup", sg.getGroupId()));
        ec2Service.describeNetworkAcls(region, List.of(),
                        Map.of("vpc-id", List.of(vpcId), "default", List.of("true"))).stream()
                .map(NetworkAcl::getNetworkAclId)
                .findFirst()
                .ifPresent(aclId -> r.getAttributes().put("DefaultNetworkAcl", aclId));
    }

    /** The blocks: an {@code AWS::EC2::VPCCidrBlock} associates and disassociates them after the VPC is provisioned. */
    @Override
    public Map<String, String> currentAttributes(StackResource resource, String region) {
        return ec2Service.describeVpcs(region, List.of(resource.getPhysicalId()), Map.of()).stream()
                .findFirst()
                .map(vpc -> Map.of("CidrBlockAssociations", cidrBlockAssociations(vpc),
                        "Ipv6CidrBlocks", ipv6CidrBlocks(vpc)))
                .orElse(Map.of());
    }

    private static String cidrBlockAssociations(Vpc vpc) {
        return vpc.getCidrBlockAssociationSet().stream()
                .map(VpcCidrBlockAssociation::getAssociationId)
                .collect(Collectors.joining(","));
    }

    private static String ipv6CidrBlocks(Vpc vpc) {
        return vpc.getIpv6CidrBlockAssociationSet().stream()
                .map(VpcIpv6CidrBlockAssociation::getIpv6CidrBlock)
                .collect(Collectors.joining(","));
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
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record: the displaced VPC was never touched. A
     * reused VPC that an update changed in place is put back from the snapshot taken before the
     * change; the snapshot is removed only after the restore succeeds, so a restore that throws
     * keeps it for a ContinueUpdateRollback retry. Without either, the update changed nothing
     * about the VPC.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode prior = CfnRollback.updateSnapshot(resource, IN_PLACE_PRIOR_ATTR);
        if (prior != null && JsonNodes.asBoolean(prior.path("replaced"), false)) {
            // Put back before the replacement's delete, which can throw after the prior VPC is named
            // again.
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, prior);
        }
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
            return true;
        }
        undoInPlace(resource);
        return true;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        CfnDeletes.safeDelete("VPC", physicalId, () -> ec2Service.deleteVpc(region, physicalId), "InvalidVpcID.NotFound");
    }

    /**
     * Records what the update is about to change on a reused VPC, only when something differs: an
     * unchanged reuse leaves no snapshot and rolls back as complete. The tags come from
     * DescribeTags, the same source {@link Ec2Tags#reconcileOwned} compares against.
     */
    private void snapshotInPlace(StackResource r, Vpc vpc, String desiredTenancy, boolean dnsSupport,
                                 boolean dnsHostnames, Set<String> ownedTags, Map<String, String> desiredTags,
                                 String priorTagKeys, String region) {
        Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, vpc.getVpcId());
        boolean tenancyChanges = isDedicatedToDefault(vpc, desiredTenancy);
        boolean changed = tenancyChanges
                || vpc.isEnableDnsSupport() != dnsSupport
                || vpc.isEnableDnsHostnames() != dnsHostnames
                || Ec2Tags.changesOwned(ownedTags, desiredTags, currentTags);
        if (!changed) {
            return;
        }
        ObjectNode prior = MAPPER.createObjectNode();
        prior.put("region", region);
        prior.put("vpcId", vpc.getVpcId());
        if (tenancyChanges) {
            prior.put("instanceTenancy", vpc.getInstanceTenancy());
        }
        prior.put("enableDnsSupport", vpc.isEnableDnsSupport());
        prior.put("enableDnsHostnames", vpc.isEnableDnsHostnames());
        Ec2Tags.snapshotOwned(prior, ownedTags, desiredTags, currentTags, priorTagKeys);
        r.getAttributes().put(IN_PLACE_PRIOR_ATTR, prior.toString());
    }

    /**
     * Puts the DNS attributes, the touched tag keys and their record back, then the tenancy last.
     * The only tenancy change applied in place is {@code dedicated} to {@code default}, and EC2
     * refuses the reverse, so a rollback of that change fails on the ModifyVpcTenancy call after
     * everything else is restored and the stack reports UPDATE_ROLLBACK_FAILED for the VPC rather
     * than claiming it is back.
     */
    private void restoreInPlace(StackResource resource, String snapshot) {
        ObjectNode prior;
        try {
            prior = (ObjectNode) MAPPER.readTree(snapshot);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable in-place snapshot on " + resource.getLogicalId(), e);
        }
        if (JsonNodes.asBoolean(prior.path("replaced"), false)) {
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, prior);
            return;
        }
        String region = JsonNodes.asText(prior.path("region"));
        String vpcId = JsonNodes.asText(prior.path("vpcId"));
        ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsSupport", JsonNodes.asText(prior.path("enableDnsSupport")));
        ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsHostnames", JsonNodes.asText(prior.path("enableDnsHostnames")));
        Ec2Tags.restoreOwned(ec2Service, region, vpcId, resource, TAG_KEYS_ATTR, prior);
        if (prior.hasNonNull("instanceTenancy")) {
            ec2Service.modifyVpcTenancy(region, vpcId, JsonNodes.asText(prior.get("instanceTenancy")));
        }
    }

    /**
     * The in-place undo handed to {@link CfnRollback#guarded}: puts a reused VPC back from its
     * snapshot. The snapshot is removed only after a successful restore, so a failed one keeps it
     * for the rollback walker's retry.
     */
    private void undoInPlace(StackResource r) {
        String snapshot = r.getAttributes().get(IN_PLACE_PRIOR_ATTR);
        if (snapshot != null) {
            restoreInPlace(r, snapshot);
            r.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        }
    }

    /**
     * The VPC this stack resource already points at, when an UpdateStack re-invocation left it
     * unchanged. {@code provision()} re-runs for every resource on every update, so creating
     * unconditionally would mint a fresh VPC id and silently orphan every subnet, route table and
     * security group that referenced the old one.
     *
     * <p>Returns {@code null} for a fresh create, for a CidrBlock change or an InstanceTenancy
     * change other than {@code dedicated} to {@code default} (which AWS treats as a replacement),
     * or when the VPC is gone from the backend - the caller then creates.
     *
     * <p>The prior id is the one the context captured, not the one on the {@link StackResource}:
     * {@code provision} assigns the new id onto that resource as it runs, so a resource-derived
     * check flips from create to update mid-method.
     */
    private Vpc existingVpcToReconcile(String priorPhysicalId, String cidr, String tenancy, String region) {
        if (priorPhysicalId == null || priorPhysicalId.isBlank()) {
            return null;
        }
        Vpc existing = ec2Service.describeVpcs(region, List.of(priorPhysicalId), Map.of())
                .stream().findFirst().orElse(null);
        if (existing == null) {
            return null;
        }
        // A changed CidrBlock is a replacement on AWS, so let the caller create a new VPC. Compare both
        // sides canonically (10.0.0.5/16 is 10.0.0.0/16): a VPC saved before canonicalization may
        // still hold host bits.
        if (cidr != null && !cidr.isBlank()
                && !CidrCanonicalizer.sameBlock(cidr, existing.getCidrBlock())) {
            return null;
        }
        // ModifyVpcTenancy only goes dedicated -> default; every other tenancy change replaces.
        if (!tenancy.equals(existing.getInstanceTenancy()) && !isDedicatedToDefault(existing, tenancy)) {
            return null;
        }
        return existing;
    }

    private static boolean isDedicatedToDefault(Vpc existing, String desiredTenancy) {
        return DEDICATED_TENANCY.equals(existing.getInstanceTenancy()) && DEFAULT_TENANCY.equals(desiredTenancy);
    }
}
