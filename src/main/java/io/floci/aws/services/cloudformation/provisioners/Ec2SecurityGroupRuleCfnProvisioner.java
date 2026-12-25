package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for the standalone security-group rule resources:
 * {@code AWS::EC2::SecurityGroupIngress} and {@code AWS::EC2::SecurityGroupEgress} (issue #1992).
 *
 * <p>The rule-object to {@link IpPermission} mapping lives here as
 * {@link #toIpPermission(JsonNode, CloudFormationTemplateEngine)} because the inline
 * {@code SecurityGroupIngress}/{@code SecurityGroupEgress} properties of
 * {@code AWS::EC2::SecurityGroup} take the same shape. {@link Ec2SecurityGroupCfnProvisioner}
 * provisions the group and calls this method, so there is one mapping rather than two.
 */
@ApplicationScoped
public class Ec2SecurityGroupRuleCfnProvisioner implements CfnResourceProvisioner {

    private static final String INGRESS = "AWS::EC2::SecurityGroupIngress";
    private static final String EGRESS = "AWS::EC2::SecurityGroupEgress";
    /** The description an in-place update replaced, for {@link #rollbackUpdate} to put back. */
    static final String DESCRIPTION_SNAPSHOT_ATTR = "__FlociSgRuleDescription";

    private final Ec2Service ec2Service;

    @Inject
    public Ec2SecurityGroupRuleCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INGRESS, EGRESS);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean ingress = switch (r.getResourceType()) {
            case INGRESS -> true;
            case EGRESS -> false;
            default -> throw new IllegalStateException(
                    "Ec2SecurityGroupRuleCfnProvisioner cannot handle " + r.getResourceType());
        };

        String groupId = resolveGroupId(props, ctx);
        IpPermission perm = toIpPermission(props, ctx.engine());

        // UpdateStack re-executes every resource with the physical id it got at create time, and the
        // authorize APIs are append-only, so the rule the previous execution created has to go:
        // otherwise an unchanged rule doubles up on the group, and a changed one leaves its old
        // permission behind. These resources are immutable in CloudFormation — every property change
        // is a replacement — so the update semantics are authorize-then-revoke.
        //
        // Authorize first, revoke second. The other order leaves the group with neither rule when
        // the new authorization fails, and rollback keeps the old physical id without recreating
        // its permission, so the stack settles as UPDATE_ROLLBACK_COMPLETE minus a valid rule.
        String previousRuleId = r.getPhysicalId();

        boolean hadPrevious = previousRuleId != null && previousRuleId.startsWith("sgr-");
        List<SecurityGroupRule> rules;
        SecurityGroupRule takenOver = null;
        try {
            rules = authorize(ingress, ctx.region(), groupId, perm);
        } catch (AwsException e) {
            if (!"InvalidPermission.Duplicate".equals(e.getErrorCode())) {
                throw e;
            }
            // A change to the description alone names the very rule the previous run created, which EC2
            // rejects as a duplicate. That rule already stands, so only its description is updated;
            // a duplicate of any other rule is a real failure, except of the group's default egress.
            Optional<SecurityGroupRule> same = hadPrevious
                    ? findSameCidrRule(ctx.region(), groupId, previousRuleId, perm) : Optional.empty();
            if (same.isPresent()) {
                ObjectNode prior = JacksonConfig.jsonMapper().createObjectNode()
                        .put("region", ctx.region()).put("groupId", groupId).put("ruleId", previousRuleId);
                prior.put("description", same.get().getDescription());
                r.getAttributes().put(DESCRIPTION_SNAPSHOT_ATTR, prior.toString());
                describe(ctx.region(), groupId, same.get(), perm);
                r.getAttributes().put("Id", previousRuleId);
                return;
            }
            takenOver = ingress ? null : findDefaultEgressRule(groupId, perm, ctx).orElse(null);
            if (takenOver == null) {
                throw e;
            }
            rules = List.of(takenOver);
        }

        Map<String, String> priorAttributes = new HashMap<>(r.getAttributes());
        // Ref and Fn::GetAtt Id both return the rule id, as they do in CloudFormation. The logical
        // id is only a fallback for the (unreachable in practice) case of no rule being recorded —
        // a null physical id would make the stack skip this resource on delete.
        String ruleId = !rules.isEmpty() && rules.get(0).getSecurityGroupRuleId() != null
                ? rules.get(0).getSecurityGroupRuleId()
                : r.getLogicalId();
        if (takenOver != null) {
            // Before the resource names the rule, so a failure here leaves the default to the group.
            revokeDefaultEgress(groupId, ruleId, ctx);
            describe(ctx.region(), groupId, takenOver, perm);
        }
        r.setPhysicalId(ruleId);
        r.getAttributes().put("Id", ruleId);
        if (!ingress && takenOver == null) {
            CfnRollback.guarded(r, ctx, true, () -> ec2Service.deleteSecurityGroupRule(ctx.region(), ruleId),
                    () -> { }, () -> revokeDefaultEgress(groupId, ruleId, ctx));
        }
        if (hadPrevious && rules.stream().anyMatch(Ec2SecurityGroupRuleCfnProvisioner::isAllTrafficEgress)) {
            // An update that replaces a rule with one equal to the default can still fail, so the
            // previous rule stands until it commits.
            ReplacementCleanup.record(r, ctx, priorAttributes);
        } else if (hadPrevious) {
            ec2Service.deleteSecurityGroupRule(ctx.region(), previousRuleId);
        }
    }

    /** A description-only update records no replacement, so the default would leave the snapshot behind. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(DESCRIPTION_SNAPSHOT_ATTR);
        return CfnResourceProvisioner.super.completeUpdate(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(DESCRIPTION_SNAPSHOT_ATTR);
        CfnResourceProvisioner.super.clearUpdate(resource);
    }

    /**
     * Puts back the description an update changed in place. Any other update replaced the rule, which
     * the default rollback handles only when it recorded the replacement.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode prior = CfnRollback.updateSnapshot(resource, DESCRIPTION_SNAPSHOT_ATTR);
        if (prior == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        String description = JsonNodes.asText(prior.path("description"), "");
        ec2Service.modifySecurityGroupRules(JsonNodes.asText(prior.path("region")), JsonNodes.asText(prior.path("groupId")),
                List.of(Map.of("SecurityGroupRuleId", JsonNodes.asText(prior.path("ruleId")), "Description", description)));
        resource.getAttributes().remove(DESCRIPTION_SNAPSHOT_ATTR);
        return true;
    }

    private List<SecurityGroupRule> authorize(boolean ingress, String region, String groupId, IpPermission perm) {
        return ingress
                ? ec2Service.authorizeSecurityGroupIngress(region, groupId, List.of(perm))
                : ec2Service.authorizeSecurityGroupEgress(region, groupId, List.of(perm));
    }

    /**
     * The recorded rule, if it is the CIDR rule {@code perm} declares, protocol and ports as the
     * template spells them; an all-traffic rule has no ports, whatever the template names. shortcut: a
     * template that respells the protocol (tcp to 6) in the same update is not recognised, and fails as
     * the duplicate it is.
     */
    private Optional<SecurityGroupRule> findSameCidrRule(String region, String groupId, String ruleId, IpPermission perm) {
        return ec2Service.describeSecurityGroupRules(region, List.of(groupId), List.of(ruleId)).stream()
                .filter(rule -> Objects.equals(rule.getIpProtocol(), perm.getIpProtocol())
                        && ("-1".equals(rule.getIpProtocol())
                                || Objects.equals(rule.getFromPort(), perm.getFromPort())
                                && Objects.equals(rule.getToPort(), perm.getToPort()))
                        && sameCidr(rule, perm))
                .findFirst();
    }

    private static boolean sameCidr(SecurityGroupRule rule, IpPermission perm) {
        String cidr4 = perm.getIpRanges().isEmpty() ? null : perm.getIpRanges().getFirst().getCidrIp();
        String cidr6 = perm.getIpv6Ranges().isEmpty() ? null : perm.getIpv6Ranges().getFirst().getCidrIpv6();
        return (cidr4 == null ? rule.getCidrIpv4() == null : CidrCanonicalizer.sameBlock(rule.getCidrIpv4(), cidr4))
                && (cidr6 == null ? rule.getCidrIpv6() == null : CidrCanonicalizer.sameBlock(rule.getCidrIpv6(), cidr6));
    }

    /** Gives a CIDR rule that stands already the description {@code perm} declares for it. */
    private void describe(String region, String groupId, SecurityGroupRule rule, IpPermission perm) {
        String description = perm.getIpRanges().isEmpty()
                ? perm.getIpv6Ranges().getFirst().getDescription() : perm.getIpRanges().getFirst().getDescription();
        if (!Objects.equals(rule.getDescription(), description)) {
            ec2Service.modifySecurityGroupRules(region, groupId, List.of(Map.of(
                    "SecurityGroupRuleId", rule.getSecurityGroupRuleId(),
                    "Description", description == null ? "" : description)));
        }
    }

    /**
     * The rule EC2 gave the stack's group when it was created, if that is what {@code perm} declares.
     * The declared rule takes its place rather than failing as a duplicate: CDK writes one for every
     * group with {@code disableInlineRules} and {@code allowAllOutbound}.
     */
    private Optional<SecurityGroupRule> findDefaultEgressRule(String groupId, IpPermission perm, ProvisionContext ctx) {
        return defaultEgressRules(groupId, ctx).stream()
                .filter(rule -> "-1".equals(perm.getIpProtocol()) && sameCidr(rule, perm))
                .findFirst();
    }

    /**
     * Revokes the default egress rules of the stack's group, IPv4 and IPv6, once a separate egress rule
     * stands on it, as CloudFormation does. Nothing puts them back later.
     */
    private void revokeDefaultEgress(String groupId, String separateRuleId, ProvisionContext ctx) {
        for (SecurityGroupRule rule : defaultEgressRules(groupId, ctx)) {
            if (!separateRuleId.equals(rule.getSecurityGroupRuleId())) {
                ec2Service.deleteSecurityGroupRule(ctx.region(), rule.getSecurityGroupRuleId());
            }
        }
    }

    /**
     * The default egress rules of a group of this stack. A group outside the stack has none here: another
     * stack may declare the rule, which this one cannot see.
     */
    private List<SecurityGroupRule> defaultEgressRules(String groupId, ProvisionContext ctx) {
        return ctx.engine().attributesOf("AWS::EC2::SecurityGroup", groupId)
                .map(group -> defaultEgressRules(ec2Service, groupId,
                        rule -> Ec2SecurityGroupCfnProvisioner.declaresInline(group, rule), ctx))
                .orElse(List.of());
    }

    /**
     * The rules EC2 gave the group by itself. A rule that a resource of the stack already declares, on
     * its own or inline, is not a default any more, nor is one that this update replaced and a rollback
     * puts back.
     */
    static List<SecurityGroupRule> defaultEgressRules(Ec2Service ec2Service, String groupId,
                                                      Predicate<SecurityGroupRule> declaredInline,
                                                      ProvisionContext ctx) {
        return ec2Service.describeSecurityGroupRules(ctx.region(), List.of(groupId), List.of()).stream()
                .filter(rule -> isAllTrafficEgress(rule) && rule.getDescription() == null)
                .filter(rule -> !ctx.engine().hasPhysicalId(rule.getSecurityGroupRuleId())
                        && ctx.engine().resourceAttributes().stream().noneMatch(attributes ->
                                ReplacementCleanup.owesDelete(attributes, rule.getSecurityGroupRuleId()))
                        && !declaredInline.test(rule))
                .toList();
    }

    private static boolean isAllTrafficEgress(SecurityGroupRule rule) {
        return rule.isEgress() && "-1".equals(rule.getIpProtocol())
                && ("0.0.0.0/0".equals(rule.getCidrIpv4()) || "::/0".equals(rule.getCidrIpv6()));
    }

    /**
     * True when the group declares the rule inline too and has no other record of it, as after an
     * update that moved the rule into the group: the group did not authorize again what it had.
     */
    @Override
    public boolean isDeclaredElsewhere(StackResource resource, String region,
                                       Collection<StackResource> stackResources) {
        String ruleId = resource.getPhysicalId();
        if (ruleId == null || !ruleId.startsWith("sgr-")) {
            return false;
        }
        SecurityGroupRule rule = ec2Service.describeSecurityGroupRules(region, List.of(), List.of(ruleId)).stream()
                .findFirst().orElse(null);
        if (rule == null || rule.getGroupId() == null || stackResources.stream()
                .filter(group -> rule.getGroupId().equals(group.getPhysicalId()))
                .noneMatch(group -> Ec2SecurityGroupCfnProvisioner.declaresInline(group.getAttributes(), rule))) {
            return false;
        }
        String key = Ec2SecurityGroupCfnProvisioner.ruleKey(rule);
        return ec2Service.describeSecurityGroupRules(region, List.of(rule.getGroupId()), List.of()).stream()
                .noneMatch(other -> other.isEgress() == rule.isEgress()
                        && !ruleId.equals(other.getSecurityGroupRuleId())
                        && key.equals(Ec2SecurityGroupCfnProvisioner.ruleKey(other)));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || !physicalId.startsWith("sgr-")) {
            return;
        }
        // A standalone rule can target a group that outlives the stack, so the permission has to be
        // revoked explicitly. deleteSecurityGroupRule already absorbs the two cases a stack delete
        // runs into, returning false for a rule that is no longer recorded and succeeding when the
        // group itself is gone, so a throw from here is a real failure and belongs to the caller.
        ec2Service.deleteSecurityGroupRule(region, physicalId);
    }

    /**
     * Maps a CloudFormation rule object — the properties of a standalone
     * SecurityGroupIngress/Egress resource, or one entry of a security group's inline
     * {@code SecurityGroupIngress}/{@code SecurityGroupEgress} list — onto the EC2 model.
     */
    public static IpPermission toIpPermission(JsonNode rule, CloudFormationTemplateEngine engine) {
        IpPermission perm = new IpPermission();
        String protocol = resolve(rule, "IpProtocol", engine);
        perm.setIpProtocol(protocol != null ? protocol : "-1");
        Integer fromPort = resolvePort(rule, "FromPort", engine);
        if (fromPort != null) {
            perm.setFromPort(fromPort);
        }
        Integer toPort = resolvePort(rule, "ToPort", engine);
        if (toPort != null) {
            perm.setToPort(toPort);
        }
        // One Description property covers whichever peer the rule names, matching CloudFormation.
        String description = resolve(rule, "Description", engine);
        String cidr = resolve(rule, "CidrIp", engine);
        String cidr6 = resolve(rule, "CidrIpv6", engine);
        String peerGroup = firstNonBlank(
                resolve(rule, "SourceSecurityGroupId", engine),
                resolve(rule, "DestinationSecurityGroupId", engine));
        // Ingress also names a peer by group name, with an owner id for a group in another
        // account. Egress has no name variant. Counting only the id form rejected a template
        // that did name exactly one source.
        String peerGroupName = resolve(rule, "SourceSecurityGroupName", engine);
        String peerGroupOwner = resolve(rule, "SourceSecurityGroupOwnerId", engine);
        String prefixList = firstNonBlank(
                resolve(rule, "SourcePrefixListId", engine),
                resolve(rule, "DestinationPrefixListId", engine));

        // "You must specify exactly one of the following sources: an IPv4 address range, an IPv6
        // address range, a prefix list, or a security group." Naming several used to authorize a
        // rule record per peer while only the first id was kept, so delete revoked one of them and
        // an update left the others on the group.
        String peer = firstNonBlank(peerGroup, peerGroupName);
        long sources = Stream.of(cidr, cidr6, peer, prefixList)
                .filter(s -> s != null && !s.isBlank())
                .count();
        // Exactly one, so zero is rejected too. Letting none through sent an IpPermission naming
        // no peer at all, which the stack then reported as successfully provisioned.
        if (sources != 1) {
            throw new AwsException("ValidationError",
                    "A security group rule must specify exactly one of CidrIp, CidrIpv6, "
                    + "a prefix list, or a security group.", 400);
        }

        if (cidr != null && !cidr.isBlank()) {
            IpRange range = new IpRange();
            range.setCidrIp(cidr);
            range.setDescription(description);
            perm.getIpRanges().add(range);
        }
        if (cidr6 != null && !cidr6.isBlank()) {
            Ipv6Range range6 = new Ipv6Range();
            range6.setCidrIpv6(cidr6);
            range6.setDescription(description);
            perm.getIpv6Ranges().add(range6);
        }
        if (peer != null && !peer.isBlank()) {
            UserIdGroupPair pair = new UserIdGroupPair();
            // Ec2Service resolves a name to an id on authorize, before it records the rule, so the
            // name form is handed over as-is rather than resolved twice.
            if (peerGroup != null && !peerGroup.isBlank()) {
                pair.setGroupId(peerGroup);
            } else {
                pair.setGroupName(peerGroupName);
            }
            if (peerGroupOwner != null && !peerGroupOwner.isBlank()) {
                pair.setUserId(peerGroupOwner);
            }
            pair.setDescription(description);
            perm.getUserIdGroupPairs().add(pair);
        }
        return perm;
    }

    /**
     * GroupId is the VPC form. GroupName is the EC2-Classic/default-VPC form: look the group up by
     * name so the rule lands on it, falling back to the raw name so a miss reports what was asked
     * for rather than {@code null}.
     */
    private String resolveGroupId(JsonNode props, ProvisionContext ctx) {
        String groupId = ctx.resolveOptional(props, "GroupId");
        if (groupId != null && !groupId.isBlank()) {
            return groupId;
        }
        String groupName = ctx.resolveOptional(props, "GroupName");
        if (groupName == null || groupName.isBlank()) {
            return null;
        }
        return ec2Service.describeSecurityGroups(ctx.region(), List.of(), List.of(groupName), Map.of())
                .stream()
                .map(SecurityGroup::getGroupId)
                .findFirst()
                .orElse(groupName);
    }

    /**
     * A port written as a literal number, or as an intrinsic naming one: a {@code Ref} to a
     * {@code Number} parameter, an {@code Fn::If} branch, a mapping value. Reading the raw node
     * with {@link JsonNodes#asInt} stored every intrinsic form as port 0 while the stack still
     * reported success, so the value goes through the engine like every other property here,
     * with {@link ProvisionContext#resolveOptionalInt} deciding what counts as absent
     * ({@code AWS::NoValue} leaves the port unset) and refusing a value that is no integer.
     */
    private static Integer resolvePort(JsonNode rule, String name, CloudFormationTemplateEngine engine) {
        return ProvisionContext.resolveOptionalInt(rule, name, engine);
    }

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred != null && !preferred.isBlank() ? preferred : fallback;
    }

    private static String resolve(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return engine.resolve(props.get(name));
    }
}
