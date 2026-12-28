package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The standalone security-group rule provisioner in isolation: property mapping, the
 * revoke-before-authorize that keeps UpdateStack from duplicating rules, and the delete that keeps a
 * rule from outliving its stack on a group that survives it (issue #1992).
 */
class Ec2SecurityGroupRuleCfnProvisionerTest {

    private static final String INGRESS = "AWS::EC2::SecurityGroupIngress";
    private static final String EGRESS = "AWS::EC2::SecurityGroupEgress";

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2SecurityGroupRuleCfnProvisioner provisioner = new Ec2SecurityGroupRuleCfnProvisioner(ec2);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx(Map.of());
    }

    /** A context whose engine resolves a {@code Ref} to {@code parameters}, and any other name to blank. */
    private ProvisionContext ctx(Map<String, String> parameters) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node != null && node.has("Ref")) {
                return parameters.getOrDefault(JsonNodes.asText(node.get("Ref")), "");
            }
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private SecurityGroupRule rule(String id) {
        SecurityGroupRule rule = new SecurityGroupRule();
        rule.setSecurityGroupRuleId(id);
        return rule;
    }

    @SuppressWarnings("unchecked")
    private IpPermission authorizedIngress() {
        ArgumentCaptor<List<IpPermission>> perms = ArgumentCaptor.forClass(List.class);
        verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), anyString(), perms.capture());
        return perms.getValue().get(0);
    }

    @Test
    void ingressAuthorizesCidrRuleAndExposesRuleId() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-abc")));
        StackResource r = resource(INGRESS, "WebIngress");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("FromPort", 443)
                .put("ToPort", 443)
                .put("CidrIp", "10.0.0.0/16")
                .put("Description", "https from vpc");

        provisioner.provision(r, props, ctx());

        assertEquals("sgr-abc", r.getPhysicalId());
        assertEquals("sgr-abc", r.getAttributes().get("Id"));
        IpPermission perm = authorizedIngress();
        assertEquals("tcp", perm.getIpProtocol());
        assertEquals(443, perm.getFromPort().intValue());
        assertEquals(443, perm.getToPort().intValue());
        assertEquals("10.0.0.0/16", perm.getIpRanges().get(0).getCidrIp());
        assertEquals("https from vpc", perm.getIpRanges().get(0).getDescription());
        verify(ec2, never()).authorizeSecurityGroupEgress(anyString(), anyString(), anyList());
    }

    private ObjectNode ingressWithPortRefs(String from, String to) {
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("CidrIp", "10.0.0.0/16");
        props.putObject("FromPort").put("Ref", from);
        props.putObject("ToPort").put("Ref", to);
        return props;
    }

    @Test
    void portsGivenAsARefTakeTheParameterValues() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-abc")));

        provisioner.provision(resource(INGRESS, "WebIngress"), ingressWithPortRefs("From", "To"),
                ctx(Map.of("From", "8000", "To", "8010")));

        IpPermission perm = authorizedIngress();
        assertEquals(8000, perm.getFromPort());
        assertEquals(8010, perm.getToPort());
    }

    @Test
    void aPortThatResolvesToMinusOneIsKept() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-abc")));

        provisioner.provision(resource(INGRESS, "PingIngress"),
                ingressWithPortRefs("Type", "Code").put("IpProtocol", "icmp"),
                ctx(Map.of("Type", "8", "Code", "-1")));

        assertEquals("8 -1", ports(authorizedIngress()));
    }

    @Test
    void portsThatResolveToNoValueStayUnset() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-abc")));

        provisioner.provision(resource(INGRESS, "WebIngress"),
                ingressWithPortRefs("AWS::NoValue", "AWS::NoValue"), ctx());

        IpPermission perm = authorizedIngress();
        assertNull(perm.getFromPort());
        assertNull(perm.getToPort());
    }

    @Test
    void aPortThatIsNoIntegerIsRefused() {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(INGRESS, "WebIngress"), ingressWithPortRefs("From", "To"),
                ctx(Map.of("From", "https", "To", "443"))));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Value of property FromPort must be an integer.", failure.getMessage());
        verifyNoInteractions(ec2);
    }

    @Test
    void anUpdateToAPortThatIsNoIntegerKeepsThePreviousRule() {
        StackResource r = resource(EGRESS, "WebEgress");
        r.setPhysicalId("sgr-old");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                r, ingressWithPortRefs("From", "To"), ctx(Map.of("From", "443", "To", "https"))));

        assertEquals("Value of property ToPort must be an integer.", failure.getMessage());
        assertEquals("sgr-old", r.getPhysicalId());
        verifyNoInteractions(ec2);
    }

    @Test
    void anUpdateReplacesARuleStoredWithPortZero() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-new")));
        StackResource r = resource(INGRESS, "WebIngress");
        r.setPhysicalId("sgr-old");

        provisioner.provision(r, ingressWithPortRefs("From", "To"), ctx(Map.of("From", "8000", "To", "8010")));

        assertEquals("sgr-new", r.getPhysicalId());
        assertEquals(8000, authorizedIngress().getFromPort());
        verify(ec2).deleteSecurityGroupRule("us-east-1", "sgr-old");
    }

    @Test
    void literalPortsAreKeptAsWritten() {
        CloudFormationTemplateEngine engine = ctx().engine();
        ObjectNode range = mapper.createObjectNode().put("IpProtocol", "tcp").put("CidrIp", "10.0.0.0/16")
                .put("FromPort", 0).put("ToPort", "65535");
        ObjectNode icmp = mapper.createObjectNode().put("IpProtocol", "icmp").put("CidrIp", "10.0.0.0/16")
                .put("FromPort", 8).put("ToPort", -1);
        ObjectNode allTraffic = mapper.createObjectNode().put("IpProtocol", "-1").put("CidrIp", "10.0.0.0/16");

        assertEquals("0 65535", ports(Ec2SecurityGroupRuleCfnProvisioner.toIpPermission(range, engine)));
        assertEquals("8 -1", ports(Ec2SecurityGroupRuleCfnProvisioner.toIpPermission(icmp, engine)));
        assertEquals("null null", ports(Ec2SecurityGroupRuleCfnProvisioner.toIpPermission(allTraffic, engine)));
    }

    private static String ports(IpPermission permission) {
        return permission.getFromPort() + " " + permission.getToPort();
    }

    @Test
    void aDescriptionOnlyChangeUpdatesThePreviousRuleInsteadOfFailingAsADuplicate() {
        SecurityGroupRule previous = rule("sgr-old");
        previous.setIpProtocol("tcp");
        previous.setFromPort(443);
        previous.setToPort(443);
        previous.setCidrIpv4("10.0.0.0/16");
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenThrow(new AwsException("InvalidPermission.Duplicate", "exists", 400));
        when(ec2.describeSecurityGroupRules("us-east-1", List.of("sg-123"), List.of("sgr-old")))
                .thenReturn(List.of(previous));
        StackResource r = resource(INGRESS, "WebIngress");
        r.setPhysicalId("sgr-old");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123").put("IpProtocol", "tcp").put("FromPort", 443).put("ToPort", 443)
                .put("CidrIp", "10.0.0.5/16").put("Description", "new text");

        provisioner.provision(r, props, ctx());

        assertEquals("sgr-old", r.getPhysicalId());
        verify(ec2).modifySecurityGroupRules("us-east-1", "sg-123",
                List.of(Map.of("SecurityGroupRuleId", "sgr-old", "Description", "new text")));
        verify(ec2, never()).deleteSecurityGroupRule(anyString(), anyString());
    }

    @Test
    void rollingBackADescriptionOnlyChangeRestoresTheOldDescription() {
        SecurityGroupRule previous = rule("sgr-old");
        previous.setIpProtocol("tcp");
        previous.setFromPort(443);
        previous.setToPort(443);
        previous.setCidrIpv4("10.0.0.0/16");
        previous.setDescription("old text");
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenThrow(new AwsException("InvalidPermission.Duplicate", "exists", 400));
        when(ec2.describeSecurityGroupRules("us-east-1", List.of("sg-123"), List.of("sgr-old")))
                .thenReturn(List.of(previous));
        StackResource r = resource(INGRESS, "WebIngress");
        r.setPhysicalId("sgr-old");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123").put("IpProtocol", "tcp").put("FromPort", 443).put("ToPort", 443)
                .put("CidrIp", "10.0.0.5/16").put("Description", "new text");
        provisioner.provision(r, props, ctx());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).modifySecurityGroupRules("us-east-1", "sg-123",
                List.of(Map.of("SecurityGroupRuleId", "sgr-old", "Description", "old text")));
        assertFalse(provisioner.rollbackUpdate(r), "the snapshot is spent once the description is restored");
    }

    @Test
    void aCommittedDescriptionOnlyChangeLeavesNoSnapshotForALaterRollback() {
        SecurityGroupRule previous = rule("sgr-old");
        previous.setIpProtocol("tcp");
        previous.setFromPort(443);
        previous.setToPort(443);
        previous.setCidrIpv4("10.0.0.0/16");
        previous.setDescription("old text");
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenThrow(new AwsException("InvalidPermission.Duplicate", "exists", 400));
        when(ec2.describeSecurityGroupRules("us-east-1", List.of("sg-123"), List.of("sgr-old")))
                .thenReturn(List.of(previous));
        StackResource r = resource(INGRESS, "WebIngress");
        r.setPhysicalId("sgr-old");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123").put("IpProtocol", "tcp").put("FromPort", 443).put("ToPort", 443)
                .put("CidrIp", "10.0.0.5/16").put("Description", "new text");
        provisioner.provision(r, props, ctx());

        provisioner.completeUpdate(r);

        assertFalse(provisioner.rollbackUpdate(r), "the commit spent the snapshot, so a later rollback has nothing to undo");
        verify(ec2, never()).modifySecurityGroupRules("us-east-1", "sg-123",
                List.of(Map.of("SecurityGroupRuleId", "sgr-old", "Description", "old text")));
    }

    @Test
    void aDuplicateOfSomeOtherRuleStillFailsAndKeepsThePreviousRule() {
        SecurityGroupRule previous = rule("sgr-old");
        previous.setIpProtocol("tcp");
        previous.setFromPort(22);
        previous.setToPort(22);
        previous.setCidrIpv4("10.0.0.0/16");
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenThrow(new AwsException("InvalidPermission.Duplicate", "exists", 400));
        when(ec2.describeSecurityGroupRules("us-east-1", List.of("sg-123"), List.of("sgr-old")))
                .thenReturn(List.of(previous));
        StackResource r = resource(INGRESS, "WebIngress");
        r.setPhysicalId("sgr-old");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123").put("IpProtocol", "tcp").put("FromPort", 443).put("ToPort", 443)
                .put("CidrIp", "10.0.0.0/16");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        verify(ec2, never()).deleteSecurityGroupRule(anyString(), anyString());
    }

    @Test
    void anEgressRuleEqualToTheGroupsDefaultTakesItOver() {
        ProvisionContext ctx = ctxWithDefaultEgress(null);
        when(ctx.engine().attributesOf("AWS::EC2::SecurityGroup", "sg-123")).thenReturn(Optional.of(Map.of()));
        StackResource r = resource(EGRESS, "AllTraffic");

        provisioner.provision(r, allTraffic(), ctx);

        assertEquals("sgr-default", r.getPhysicalId());
        assertEquals("sgr-default", r.getAttributes().get("Id"));
        verify(ec2).modifySecurityGroupRules("us-east-1", "sg-123",
                List.of(Map.of("SecurityGroupRuleId", "sgr-default", "Description", "all out")));
    }

    @Test
    void theDefaultEgressOfAGroupOutsideTheStackIsADuplicate() {
        assertDuplicate(ctxWithDefaultEgress(null));
    }

    @Test
    void anAllTrafficRuleWithADescriptionIsNotTheDefault() {
        ProvisionContext ctx = ctxWithDefaultEgress("added by hand");
        when(ctx.engine().attributesOf("AWS::EC2::SecurityGroup", "sg-123")).thenReturn(Optional.of(Map.of()));

        assertDuplicate(ctx);
    }

    @Test
    void aDefaultEgressAnotherResourceOfTheStackHasIsADuplicate() {
        ProvisionContext ctx = ctxWithDefaultEgress(null);
        when(ctx.engine().attributesOf("AWS::EC2::SecurityGroup", "sg-123")).thenReturn(Optional.of(Map.of()));
        when(ctx.engine().hasPhysicalId("sgr-default")).thenReturn(true);

        assertDuplicate(ctx);
    }

    @Test
    void aDefaultEgressTheGroupDeclaresInlineIsADuplicate() {
        ProvisionContext ctx = ctxWithDefaultEgress(null);
        when(ctx.engine().attributesOf("AWS::EC2::SecurityGroup", "sg-123")).thenReturn(Optional.of(
                Map.of(Ec2SecurityGroupCfnProvisioner.EGRESS_RULES_ATTR, "-1|0.0.0.0/0|||")));

        assertDuplicate(ctx);
    }

    @Test
    void anotherEgressRuleRevokesTheDefaultOnceItStands() {
        ProvisionContext ctx = ctxWithEgressBeside(null);

        provisioner.provision(resource(EGRESS, "Https"), https(), ctx);

        InOrder order = inOrder(ec2);
        order.verify(ec2).authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-123"), anyList());
        order.verify(ec2).deleteSecurityGroupRule("us-east-1", "sgr-default");
    }

    @Test
    void anotherEgressRuleKeepsAnAllTrafficRuleWithADescription() {
        ProvisionContext ctx = ctxWithEgressBeside("added by hand");

        provisioner.provision(resource(EGRESS, "Https"), https(), ctx);

        verify(ec2, never()).deleteSecurityGroupRule(anyString(), anyString());
    }

    @Test
    void aRefusedEgressRuleKeepsTheDefault() {
        ProvisionContext ctx = ctxWithEgressBeside(null);
        when(ec2.authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenThrow(new AwsException("InvalidPermission.Malformed", "bad rule", 400));

        assertThrows(AwsException.class, () -> provisioner.provision(resource(EGRESS, "Https"), https(), ctx));

        verify(ec2, never()).deleteSecurityGroupRule(anyString(), anyString());
    }

    @Test
    void anEgressRuleIsRemovedAgainWhenTheDefaultCannotBeRevoked() {
        ProvisionContext ctx = ctxWithEgressBeside(null);
        when(ec2.deleteSecurityGroupRule("us-east-1", "sgr-default")).thenThrow(new IllegalStateException("firewall"));

        assertThrows(IllegalStateException.class,
                () -> provisioner.provision(resource(EGRESS, "Https"), https(), ctx));

        verify(ec2).deleteSecurityGroupRule("us-east-1", "sgr-https");
    }

    @Test
    void aFailedTakeoverLeavesTheDefaultToTheGroup() {
        ProvisionContext ctx = ctxWithDefaultEgress(null);
        when(ctx.engine().attributesOf("AWS::EC2::SecurityGroup", "sg-123")).thenReturn(Optional.of(Map.of()));
        SecurityGroupRule ipv4 = ec2.describeSecurityGroupRules("us-east-1", List.of("sg-123"), List.of()).getFirst();
        SecurityGroupRule ipv6 = rule("sgr-default-ipv6");
        ipv6.setEgress(true);
        ipv6.setIpProtocol("-1");
        ipv6.setCidrIpv6("::/0");
        when(ec2.describeSecurityGroupRules("us-east-1", List.of("sg-123"), List.of())).thenReturn(List.of(ipv4, ipv6));
        when(ec2.deleteSecurityGroupRule("us-east-1", "sgr-default-ipv6"))
                .thenThrow(new IllegalStateException("firewall"));
        StackResource r = resource(EGRESS, "AllTraffic");

        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, allTraffic(), ctx));

        assertNull(r.getPhysicalId());
        verify(ec2, never()).deleteSecurityGroupRule("us-east-1", "sgr-default");
        verify(ec2, never()).modifySecurityGroupRules(anyString(), anyString(), anyList());
    }

    /** A replacement that takes over a default added again by hand still leaves the old rule until the commit. */
    @Test
    void anUpdateThatTakesTheDefaultOverKeepsThePreviousRule() {
        ProvisionContext ctx = ctxWithDefaultEgress(null);
        when(ctx.engine().attributesOf("AWS::EC2::SecurityGroup", "sg-123")).thenReturn(Optional.of(Map.of()));
        StackResource r = resource(EGRESS, "Rule");
        r.setPhysicalId("sgr-old");
        r.getAttributes().put("Id", "sgr-old");
        ProvisionContext update = new ProvisionContext(ctx.engine(), "us-east-1", "000000000000", "my-stack", "sgr-old");

        provisioner.provision(r, allTraffic(), update);

        assertEquals("sgr-default", r.getPhysicalId());
        verify(ec2, never()).deleteSecurityGroupRule(anyString(), anyString());
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("sgr-old", r.getPhysicalId());
        assertEquals("sgr-old", r.getAttributes().get("Id"));
        verify(ec2).deleteSecurityGroupRule("us-east-1", "sgr-default");
    }

    /** A context for a stack's group with an all-traffic egress rule, and an authorize that accepts one beside it. */
    private ProvisionContext ctxWithEgressBeside(String description) {
        ProvisionContext ctx = ctxWithDefaultEgress(description);
        when(ctx.engine().attributesOf("AWS::EC2::SecurityGroup", "sg-123")).thenReturn(Optional.of(Map.of()));
        doReturn(List.of(rule("sgr-https"))).when(ec2)
                .authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-123"), anyList());
        return ctx;
    }

    private ObjectNode https() {
        return mapper.createObjectNode().put("GroupId", "sg-123").put("IpProtocol", "tcp")
                .put("FromPort", 443).put("ToPort", 443).put("CidrIp", "10.0.0.0/16");
    }

    /** A context for a group whose one rule allows all outbound traffic, and an authorize that repeats it. */
    private ProvisionContext ctxWithDefaultEgress(String description) {
        SecurityGroupRule rule = rule("sgr-default");
        rule.setGroupId("sg-123");
        rule.setEgress(true);
        rule.setIpProtocol("-1");
        rule.setCidrIpv4("0.0.0.0/0");
        rule.setDescription(description);
        when(ec2.authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenThrow(new AwsException("InvalidPermission.Duplicate", "exists", 400));
        when(ec2.describeSecurityGroupRules("us-east-1", List.of("sg-123"), List.of())).thenReturn(List.of(rule));
        return ctx();
    }

    private ObjectNode allTraffic() {
        return mapper.createObjectNode().put("GroupId", "sg-123").put("IpProtocol", "-1")
                .put("CidrIp", "0.0.0.0/0").put("Description", "all out");
    }

    private void assertDuplicate(ProvisionContext ctx) {
        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(EGRESS, "AllTraffic"), allTraffic(), ctx));
        assertEquals("InvalidPermission.Duplicate", refused.getErrorCode());
        verify(ec2, never()).modifySecurityGroupRules(anyString(), anyString(), anyList());
    }

    @Test
    void egressGoesToTheEgressApi() {
        when(ec2.authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-egr")));
        StackResource r = resource(EGRESS, "WebEgress");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("FromPort", 80)
                .put("ToPort", 80)
                .put("CidrIp", "0.0.0.0/0");

        provisioner.provision(r, props, ctx());

        assertEquals("sgr-egr", r.getPhysicalId());
        verify(ec2).authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-123"), anyList());
        verify(ec2, never()).authorizeSecurityGroupIngress(anyString(), anyString(), anyList());
    }

    @Test
    void ipv6RuleKeepsItsDescription() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-v6")));
        StackResource r = resource(INGRESS, "V6Ingress");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("FromPort", 22)
                .put("ToPort", 22)
                .put("CidrIpv6", "::/0")
                .put("Description", "ssh over v6");

        provisioner.provision(r, props, ctx());

        IpPermission perm = authorizedIngress();
        assertEquals("::/0", perm.getIpv6Ranges().get(0).getCidrIpv6());
        assertEquals("ssh over v6", perm.getIpv6Ranges().get(0).getDescription());
        assertTrue(perm.getIpRanges().isEmpty());
    }

    @Test
    void sourceSecurityGroupBecomesAPeerPair() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-app"), anyList()))
                .thenReturn(List.of(rule("sgr-peer")));
        StackResource r = resource(INGRESS, "AppFromWeb");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-app")
                .put("IpProtocol", "tcp")
                .put("FromPort", 8080)
                .put("ToPort", 8080)
                .put("SourceSecurityGroupId", "sg-web")
                .put("Description", "app from web");

        provisioner.provision(r, props, ctx());

        IpPermission perm = authorizedIngress();
        assertEquals("sg-web", perm.getUserIdGroupPairs().get(0).getGroupId());
        // Ec2Service reads the description off the pair, so dropping it here loses the
        // template's text from DescribeSecurityGroupRules, as it would for a cidr peer.
        assertEquals("app from web", perm.getUserIdGroupPairs().get(0).getDescription());
    }

    @Test
    @SuppressWarnings("unchecked")
    void destinationSecurityGroupBecomesAPeerPair() {
        when(ec2.authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-web"), anyList()))
                .thenReturn(List.of(rule("sgr-peer")));
        StackResource r = resource(EGRESS, "WebToApp");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-web")
                .put("IpProtocol", "tcp")
                .put("FromPort", 8080)
                .put("ToPort", 8080)
                .put("DestinationSecurityGroupId", "sg-app");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<List<IpPermission>> perms = ArgumentCaptor.forClass(List.class);
        verify(ec2).authorizeSecurityGroupEgress(eq("us-east-1"), eq("sg-web"), perms.capture());
        assertEquals("sg-app", perms.getValue().get(0).getUserIdGroupPairs().get(0).getGroupId());
    }

    @Test
    void missingProtocolDefaultsToAll() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-all")));
        StackResource r = resource(INGRESS, "AllIngress");
        ObjectNode props = mapper.createObjectNode().put("GroupId", "sg-123").put("CidrIp", "10.0.0.0/8");

        provisioner.provision(r, props, ctx());

        IpPermission perm = authorizedIngress();
        assertEquals("-1", perm.getIpProtocol());
        assertNull(perm.getFromPort());
        assertNull(perm.getToPort());
    }

    @Test
    void groupNameResolvesToTheGroupId() {
        SecurityGroup sg = new SecurityGroup();
        sg.setGroupId("sg-by-name");
        sg.setGroupName("legacy-group");
        when(ec2.describeSecurityGroups(eq("us-east-1"), eq(List.of()), eq(List.of("legacy-group")), any()))
                .thenReturn(List.of(sg));
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-by-name"), anyList()))
                .thenReturn(List.of(rule("sgr-named")));
        StackResource r = resource(INGRESS, "NamedIngress");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupName", "legacy-group")
                .put("IpProtocol", "tcp")
                .put("FromPort", 25)
                .put("ToPort", 25)
                .put("CidrIp", "10.0.0.0/8");

        provisioner.provision(r, props, ctx());

        assertEquals("sgr-named", r.getPhysicalId());
        verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-by-name"), anyList());
    }

    @Test
    void updateAuthorizesTheNewRuleBeforeRevokingThePrevious() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-new")));
        StackResource r = resource(INGRESS, "WebIngress");
        r.setPhysicalId("sgr-old"); // what the previous stack execution created
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("FromPort", 443)
                .put("ToPort", 443)
                .put("CidrIp", "10.0.0.0/16");

        provisioner.provision(r, props, ctx());

        InOrder order = inOrder(ec2);
        order.verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList());
        order.verify(ec2).deleteSecurityGroupRule("us-east-1", "sgr-old");
        assertEquals("sgr-new", r.getPhysicalId());
    }

    @Test
    void aFailedUpdateLeavesThePreviousRuleInPlace() {
        // Revoking first would leave the group with neither rule, and rollback keeps the old
        // physical id without recreating its permission.
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenThrow(new AwsException("InvalidPermission.Malformed", "bad rule", 400));
        StackResource r = resource(INGRESS, "WebIngress");
        r.setPhysicalId("sgr-old");
        ObjectNode props = mapper.createObjectNode().put("GroupId", "sg-123").put("CidrIp", "10.0.0.0/16");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        verify(ec2, never()).deleteSecurityGroupRule(anyString(), anyString());
        assertEquals("sgr-old", r.getPhysicalId());
    }

    @Test
    void createDoesNotRevokeAnything() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-123"), anyList()))
                .thenReturn(List.of(rule("sgr-new")));
        StackResource r = resource(INGRESS, "WebIngress");
        ObjectNode props = mapper.createObjectNode().put("GroupId", "sg-123").put("CidrIp", "10.0.0.0/8");

        provisioner.provision(r, props, ctx());

        verify(ec2, never()).deleteSecurityGroupRule(anyString(), anyString());
    }

    @Test
    void deleteRevokesTheRule() {
        provisioner.delete(INGRESS, "sgr-abc", "us-east-1");
        verify(ec2).deleteSecurityGroupRule("us-east-1", "sgr-abc");
    }

    @Test
    void deleteOfANonRuleIdIsANoOp() {
        // The logical-id fallback, or a null id on a resource that never got provisioned.
        provisioner.delete(EGRESS, "WebEgress", "us-east-1");
        provisioner.delete(EGRESS, null, "us-east-1");
        verifyNoInteractions(ec2);
    }

    @Test
    void deletePropagatesServiceFailures() {
        // deleteSecurityGroupRule already absorbs an unrecorded rule and an absent group, so a
        // throw is a real failure. Swallowing it reported the resource deleted while its permission
        // was still on the group.
        doThrow(new AwsException("InternalFailure", "storage down", 500))
                .when(ec2).deleteSecurityGroupRule("us-east-1", "sgr-abc");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(INGRESS, "sgr-abc", "us-east-1"));

        assertEquals("InternalFailure", failure.getErrorCode());
    }

    @Test
    void severalPeerPropertiesAreRejected() {
        // "You must specify exactly one of the following sources." Naming several authorized a rule
        // record per peer while only the first id was kept as the physical id, so delete revoked one
        // of them and the rest stayed on the group.
        StackResource r = resource(INGRESS, "WebIngress");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("CidrIp", "10.0.0.0/16")
                .put("CidrIpv6", "::/0");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ec2, never()).authorizeSecurityGroupIngress(anyString(), anyString(), anyList());
    }

    @Test
    void aPeerNamedByGroupNameCountsAsASource() {
        // The schema lists SourceSecurityGroupName beside the id form. Counting only the id meant
        // a template naming its peer by name was rejected for naming no source.
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-app"), anyList()))
                .thenReturn(List.of(rule("sgr-byname")));
        StackResource r = resource(INGRESS, "AppFromWeb");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-app")
                .put("IpProtocol", "tcp")
                .put("FromPort", 8080)
                .put("ToPort", 8080)
                .put("SourceSecurityGroupName", "web-sg")
                .put("SourceSecurityGroupOwnerId", "111111111111");

        provisioner.provision(r, props, ctx());

        // Handed over as a name. Ec2Service resolves it to an id on authorize, before it records
        // the rule, so delete still matches on the resolved id.
        UserIdGroupPair pair = authorizedIngress().getUserIdGroupPairs().get(0);
        assertEquals("web-sg", pair.getGroupName());
        assertNull(pair.getGroupId());
        assertEquals("111111111111", pair.getUserId());
    }

    @Test
    void aPeerNamedByBothIdAndNameStillCountsAsOneSource() {
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-app"), anyList()))
                .thenReturn(List.of(rule("sgr-both")));
        StackResource r = resource(INGRESS, "AppFromWeb");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-app")
                .put("IpProtocol", "tcp")
                .put("SourceSecurityGroupId", "sg-web")
                .put("SourceSecurityGroupName", "web-sg");

        provisioner.provision(r, props, ctx());

        // One peer named two ways is still one source, and the id wins.
        UserIdGroupPair pair = authorizedIngress().getUserIdGroupPairs().get(0);
        assertEquals("sg-web", pair.getGroupId());
        assertNull(pair.getGroupName());
    }

    @Test
    void aRuleNamingNoSourceAtAllIsRejected() {
        // Exactly one, so none is as invalid as several. Accepting zero sent an IpPermission
        // naming no peer, which the stack then reported as successfully provisioned.
        StackResource r = resource(INGRESS, "WebIngress");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("FromPort", 443)
                .put("ToPort", 443);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ec2, never()).authorizeSecurityGroupIngress(anyString(), anyString(), anyList());
    }

    @Test
    void aCidrAndAPeerGroupTogetherAreRejected() {
        StackResource r = resource(EGRESS, "WebEgress");
        ObjectNode props = mapper.createObjectNode()
                .put("GroupId", "sg-123")
                .put("IpProtocol", "tcp")
                .put("CidrIp", "10.0.0.0/16")
                .put("DestinationSecurityGroupId", "sg-peer");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ec2, never()).authorizeSecurityGroupEgress(anyString(), anyString(), anyList());
    }

    @Test
    void unknownResourceTypeIsRejected() {
        StackResource r = resource("AWS::EC2::SecurityGroup", "Sg");
        assertThrows(IllegalStateException.class,
                () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }

    @Test
    void registryRoutesBothStandaloneTypes() {
        CloudFormationResourceRegistry registry = new CloudFormationResourceRegistry(List.of(provisioner));
        assertEquals(provisioner, registry.forType(INGRESS).orElseThrow());
        assertEquals(provisioner, registry.forType(EGRESS).orElseThrow());
        assertTrue(registry.forType("AWS::EC2::SecurityGroup").isEmpty());
    }
}
