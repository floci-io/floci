package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The egress rules a group really holds, over a real {@link Ec2Service}, when its template declares
 * them inline: they replace the rules EC2 gives every new group.
 */
class Ec2SecurityGroupInlineEgressCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String HTTPS = """
            {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "10.0.0.0/16"}""";
    private static final String DNS = """
            {"IpProtocol": "udp", "FromPort": 53, "ToPort": 53, "CidrIp": "10.0.0.2/32"}""";
    private static final String ALL_IPV4 = """
            {"IpProtocol": "-1", "CidrIp": "0.0.0.0/0"}""";
    private static final String ALL_IPV6 = """
            {"IpProtocol": "-1", "CidrIpv6": "::/0"}""";
    private static final String HTTPS_RULE = "tcp 443 10.0.0.0/16";
    private static final String DNS_RULE = "udp 53 10.0.0.2/32";
    private static final String DEFAULT_IPV4 = "-1 null 0.0.0.0/0";
    private static final String DEFAULT_IPV6 = "-1 null ::/0";

    private final Ec2Service ec2 = spy(Ec2ServiceFixtures.mockModeService());
    private final Ec2SecurityGroupCfnProvisioner provisioner = new Ec2SecurityGroupCfnProvisioner(ec2);
    private final StackResource group = group();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createLeavesOnlyTheDeclaredRules(boolean ipv6Vpc) {
        create(vpc(ipv6Vpc), HTTPS + "," + DNS);

        assertEquals(Set.of(HTTPS_RULE, DNS_RULE), egress());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ", \"SecurityGroupEgress\": []"})
    void createWithoutARuleKeepsBothDefaults(String egressProperty) {
        String vpcId = vpc(true);
        provision(null, "{\"VpcId\": \"%s\"%s}".formatted(vpcId, egressProperty));

        assertEquals(Set.of(DEFAULT_IPV4, DEFAULT_IPV6), egress());
    }

    @Test
    void aDeclaredDefaultStandsAndTheOtherFamilysDefaultGoes() {
        create(vpc(true), ALL_IPV4);

        assertEquals(Set.of(DEFAULT_IPV4), egress());
    }

    @Test
    void bothDefaultsStandWhenBothAreDeclared() {
        create(vpc(true), ALL_IPV4 + "," + ALL_IPV6 + "," + HTTPS);

        assertEquals(Set.of(DEFAULT_IPV4, DEFAULT_IPV6, HTTPS_RULE), egress());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theUpdateThatDeclaresTheFirstRuleRemovesTheDefaults(boolean ipv6Vpc) {
        String vpcId = vpc(ipv6Vpc);
        create(vpcId, "");

        update(vpcId, HTTPS);

        assertEquals(Set.of(HTTPS_RULE), egress());
    }

    @Test
    void aChangedRuleReplacesTheOldOneAndRemovingEveryRuleLeavesNone() {
        String vpcId = vpc(true);
        create(vpcId, HTTPS);

        update(vpcId, DNS);
        assertEquals(Set.of(DNS_RULE), egress());

        update(vpcId, "");
        assertEquals(Set.of(), egress());
    }

    /** CloudFormation compares two templates, so a rule neither of them names is not its to remove. */
    @Test
    void anUpdateOfDeclaredRulesKeepsAnAllTrafficRuleAddedByHand() {
        String vpcId = vpc(false);
        create(vpcId, HTTPS);
        ec2.authorizeSecurityGroupEgress(REGION, group.getPhysicalId(), List.of(
                Ec2SecurityGroupRuleCfnProvisioner.toIpPermission(ProvisionContexts.json(ALL_IPV4),
                        ProvisionContexts.passthroughEngine())));

        update(vpcId, DNS);

        assertEquals(Set.of(DNS_RULE, DEFAULT_IPV4), egress());
    }

    @Test
    void aReplacementGroupLosesItsOwnDefaults() {
        create(vpc(false), ALL_IPV4);
        String replaced = group.getPhysicalId();

        update(vpc(true), HTTPS);

        assertNotEquals(replaced, group.getPhysicalId());
        assertEquals(Set.of(HTTPS_RULE), egress());
    }

    @Test
    void aRuleASeparateResourceHoldsStaysBesideTheFirstInlineRule() {
        String vpcId = vpc(true);
        create(vpcId, "");
        String held = ec2.describeSecurityGroupRules(REGION, List.of(group.getPhysicalId()), List.of()).stream()
                .filter(rule -> rule.getCidrIpv4() != null).findFirst().orElseThrow().getSecurityGroupRuleId();
        ProvisionContext ctx = ctx(group.getPhysicalId());
        when(ctx.engine().hasPhysicalId(held)).thenReturn(true);

        provisioner.provision(group, ProvisionContexts.json(properties(vpcId, HTTPS)), ctx);

        assertEquals(Set.of(DEFAULT_IPV4, HTTPS_RULE), egress());
    }

    /** What the update authorized goes; the default it removed does not come back. */
    @Test
    void rollingBackTheFirstRuleLeavesNone() {
        String vpcId = vpc(true);
        create(vpcId, "");
        Map<String, String> recordsBefore = new HashMap<>(group.getAttributes());
        update(vpcId, HTTPS);

        assertTrue(provisioner.rollbackUpdate(group));

        assertEquals(Set.of(), egress());
        assertEquals(recordsBefore, group.getAttributes());
    }

    /** The update did not authorize a default that stood already, so its rollback leaves that one. */
    @Test
    void rollingBackADeclaredDefaultKeepsIt() {
        String vpcId = vpc(true);
        create(vpcId, "");
        update(vpcId, ALL_IPV4 + "," + HTTPS);
        assertEquals(Set.of(DEFAULT_IPV4, HTTPS_RULE), egress());

        assertTrue(provisioner.rollbackUpdate(group));

        assertEquals(Set.of(DEFAULT_IPV4), egress());
    }

    @Test
    void aRefusedRuleInTheFirstDeclaringUpdateLeavesNone() {
        String vpcId = vpc(false);
        create(vpcId, "");
        doThrow(new AwsException("RulesPerSecurityGroupLimitExceeded", "full", 400)).when(ec2)
                .authorizeSecurityGroupEgress(anyString(), anyString(),
                        argThat(rules -> rules != null && "udp".equals(rules.getFirst().getIpProtocol())));

        AwsException refused = assertThrows(AwsException.class, () -> update(vpcId, HTTPS + "," + DNS));

        assertEquals("RulesPerSecurityGroupLimitExceeded", refused.getErrorCode());
        assertEquals(Set.of(), egress());
    }

    /** Another client can revoke the default between the read and the revoke. */
    @Test
    void aDefaultThatIsAlreadyGoneIsNotAFailure() {
        String vpcId = vpc(false);
        create(vpcId, "");
        List<SecurityGroupRule> read = ec2.describeSecurityGroupRules(REGION, List.of(group.getPhysicalId()), List.of());
        ec2.deleteSecurityGroupRule(REGION, read.getFirst().getSecurityGroupRuleId());
        when(ec2.describeSecurityGroupRules(REGION, List.of(group.getPhysicalId()), List.of()))
                .thenReturn(read).thenCallRealMethod();

        update(vpcId, HTTPS);

        assertEquals(Set.of(HTTPS_RULE), egress());
    }

    @Test
    void aGroupWhoseDefaultCannotBeRevokedIsDeletedAgain() {
        String vpcId = vpc(false);
        doThrow(new IllegalStateException("firewall")).when(ec2)
                .revokeSecurityGroupRulesByIds(anyString(), anyString(), anyList(), eq(true));

        assertThrows(IllegalStateException.class, () -> create(vpcId, HTTPS));

        assertEquals(Set.of(), egress());
        assertEquals(List.of(), ec2.describeSecurityGroups(REGION, List.of(group.getPhysicalId()), List.of(), Map.of()));
    }

    private void create(String vpcId, String rules) {
        provision(null, properties(vpcId, rules));
    }

    private void update(String vpcId, String rules) {
        provision(group.getPhysicalId(), properties(vpcId, rules));
    }

    private void provision(String priorPhysicalId, String properties) {
        provisioner.provision(group, ProvisionContexts.json(properties), ctx(priorPhysicalId));
    }

    private static ProvisionContext ctx(String priorPhysicalId) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "my-stack",
                priorPhysicalId, event -> {}, null);
    }

    private static String properties(String vpcId, String rules) {
        return "{\"VpcId\": \"%s\"%s}".formatted(vpcId,
                rules.isEmpty() ? "" : ", \"SecurityGroupEgress\": [" + rules + "]");
    }

    private String vpc(boolean ipv6) {
        return ec2.createVpc(REGION, "10.61.0.0/16", false, ipv6).getVpcId();
    }

    /** The group's egress rules as protocol, port and CIDR, which its permissions must match. */
    private Set<String> egress() {
        List<SecurityGroupRule> rules = ec2.describeSecurityGroupRules(REGION, List.of(group.getPhysicalId()), List.of());
        Set<String> spelled = new HashSet<>();
        for (SecurityGroupRule rule : rules) {
            assertTrue(rule.isEgress());
            assertTrue(spelled.add(rule.getIpProtocol() + " " + rule.getFromPort() + " "
                    + (rule.getCidrIpv4() != null ? rule.getCidrIpv4() : rule.getCidrIpv6())));
        }
        Set<String> permitted = new HashSet<>();
        for (SecurityGroup current : ec2.describeSecurityGroups(REGION, List.of(group.getPhysicalId()), List.of(), Map.of())) {
            for (IpPermission permission : current.getIpPermissionsEgress()) {
                String shape = permission.getIpProtocol() + " " + permission.getFromPort() + " ";
                permission.getIpRanges().forEach(range -> permitted.add(shape + range.getCidrIp()));
                permission.getIpv6Ranges().forEach(range -> permitted.add(shape + range.getCidrIpv6()));
            }
        }
        assertEquals(permitted, spelled);
        return spelled;
    }

    private static StackResource group() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Group");
        resource.setResourceType("AWS::EC2::SecurityGroup");
        resource.setAttributes(new HashMap<>());
        return resource;
    }
}
