package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The template CDK writes for a {@code SecurityGroup} with {@code disableInlineRules}: with
 * {@code allowAllOutbound}, its default, one {@code AWS::EC2::SecurityGroupEgress} is the rule EC2
 * gives every new group. A rule that differs from that default, separate or inline, replaces it.
 */
@QuarkusTest
class CloudFormationDefaultEgressRuleIntegrationTest {

    private static final String DESCRIPTION = "Allow all outbound traffic by default";
    private static final String DUPLICATE = "the specified rule \"peer: 0.0.0.0/0, ALL, ALLOW\" already exists";
    private static final String ALL_IPV4 = """
            "IpProtocol": "-1", "CidrIp": "0.0.0.0/0", "Description": "%s\"""".formatted(DESCRIPTION);
    private static final String ALL_IPV6 = """
            "IpProtocol": "-1", "CidrIpv6": "::/0", "Description": "Allow all outbound ipv6 traffic by default\"""";
    private static final String HTTPS = """
            "IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "10.0.0.0/16", "Description": "https\"""";

    private static final String DNS = """
            "IpProtocol": "udp", "FromPort": 53, "ToPort": 53, "CidrIp": "10.0.0.2/32\"""";
    private static final String UNDESCRIBED_ALL_IPV4 = "\"IpProtocol\": \"-1\", \"CidrIp\": \"0.0.0.0/0\"";

    // Registered before the stack, so the VPC is deleted after the stack that uses it.
    @Order(1)
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Order(2)
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-default-egress");

    @Test
    void egressResourceEqualToTheDefaultRuleTakesItOver() {
        Stack created = stack.create(template("", egress("AllTraffic", ALL_IPV4), ref("AllTraffic")));

        SecurityGroupRule rule = onlyEgressRule(created);
        assertEquals(CfnStackWaits.output(created, "AllTraffic"), rule.securityGroupRuleId());
        assertEquals("-1", rule.ipProtocol());
        assertEquals("0.0.0.0/0", rule.cidrIpv4());
        assertEquals(DESCRIPTION, rule.description());
    }

    @Test
    void bothDefaultRulesOfAGroupInAnIpv6VpcCanBeDeclared() {
        Stack created = stack.create(template(inIpv6Vpc(),
                egress("AllTraffic", ALL_IPV4) + egress("AllIpv6Traffic", ALL_IPV6),
                ref("AllTraffic") + ref("AllIpv6Traffic")));

        Map<String, String> idsByCidr = rules(created).stream().collect(Collectors.toMap(
                rule -> rule.cidrIpv4() != null ? rule.cidrIpv4() : rule.cidrIpv6(),
                SecurityGroupRule::securityGroupRuleId));
        assertEquals(Map.of("0.0.0.0/0", CfnStackWaits.output(created, "AllTraffic"),
                "::/0", CfnStackWaits.output(created, "AllIpv6Traffic")), idsByCidr);
    }

    @Test
    void separateEgressRulesReplaceTheDefaultRule() {
        Stack created = stack.create(template("", egress("Https", HTTPS) + egress("Dns", DNS),
                ref("Https") + ref("Dns")));

        assertEquals(Set.of(CfnStackWaits.output(created, "Https"), CfnStackWaits.output(created, "Dns")),
                byId(rules(created)).keySet());
    }

    @Test
    void aSeparateEgressRuleReplacesBothDefaultRulesInAnIpv6Vpc() {
        Stack created = stack.create(template(inIpv6Vpc(), egress("Https", HTTPS), ref("Https")));

        assertEquals(CfnStackWaits.output(created, "Https"), onlyEgressRule(created).securityGroupRuleId());
    }

    @Test
    void takingOverTheIpv4DefaultRuleRemovesTheIpv6One() {
        Stack created = stack.create(template(inIpv6Vpc(), egress("AllTraffic", ALL_IPV4), ref("AllTraffic")));

        assertEquals(CfnStackWaits.output(created, "AllTraffic"), onlyEgressRule(created).securityGroupRuleId());
    }

    /** The rule equal to the default has no description here, so only its resource tells it from the default. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDeclaredDefaultRuleStandsBesideAnotherSeparateRule(boolean defaultFirst) {
        String all = egress("AllTraffic", UNDESCRIBED_ALL_IPV4);
        String https = egress("Https", HTTPS);
        Stack created = stack.create(template("", defaultFirst ? all + https : https + all,
                ref("AllTraffic") + ref("Https")));

        assertEquals(Set.of(CfnStackWaits.output(created, "AllTraffic"), CfnStackWaits.output(created, "Https")),
                byId(rules(created)).keySet());
    }

    @Test
    void aDefaultRuleTheGroupDeclaresInlineStandsBesideASeparateRule() {
        Stack created = stack.create(template(inlineEgress(UNDESCRIBED_ALL_IPV4),
                egress("Https", HTTPS), ""));

        assertEquals(Set.of("0.0.0.0/0", "10.0.0.0/16"), cidrs(created));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inlineEgressRulesReplaceTheDefaultRules(boolean ipv6Vpc) {
        String vpc = ipv6Vpc ? inIpv6Vpc() : "";
        Stack created = stack.create(template(vpc + inlineEgress(HTTPS, DNS), "", ""));

        assertEquals(Set.of("10.0.0.0/16", "10.0.0.2/32"), cidrs(created));
    }

    @Test
    void anEmptyInlineEgressListKeepsTheDefaultRules() {
        Stack created = stack.create(template(inIpv6Vpc() + inlineEgress(), "", ""));

        assertEquals(Set.of("0.0.0.0/0", "::/0"), cidrs(created));
    }

    @Test
    void anInlineAndASeparateEgressRuleReplaceTheDefaultRule() {
        Stack created = stack.create(template(inlineEgress(HTTPS), egress("Dns", DNS), ""));

        assertEquals(Set.of("10.0.0.0/16", "10.0.0.2/32"), cidrs(created));
    }

    @Test
    void inlineEgressRulesAddedChangedAndRemovedByUpdatesNeverBringTheDefaultBack() {
        String vpc = inIpv6Vpc();
        stack.create(template(vpc, "", ""));

        assertEquals(Set.of("10.0.0.0/16"),
                cidrs(stack.update(template(vpc + inlineEgress(HTTPS), "", ""), "UPDATE_COMPLETE")));
        assertEquals(Set.of("10.0.0.2/32"),
                cidrs(stack.update(template(vpc + inlineEgress(DNS), "", ""), "UPDATE_COMPLETE")));
        assertEquals(Set.of(), cidrs(stack.update(template(vpc, "", ""), "UPDATE_COMPLETE")));
    }

    @Test
    void rollingBackTheUpdateThatAddedTheFirstInlineEgressRuleLeavesNone() {
        stack.create(template("", "", ""));

        Stack rolledBack = stack.update(template(inlineEgress(HTTPS),
                CfnStackWaits.failingResourceAfter("Group"), ""), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of(), cidrs(rolledBack));
    }

    /** The default does not come back with the rule that replaced it. */
    @Test
    void anUpdateThatAddsAndThenRemovesTheFirstEgressRuleLeavesNone() {
        stack.create(template("", "", ""));

        Stack added = stack.update(template("", egress("Https", HTTPS), ref("Https")), "UPDATE_COMPLETE");
        assertEquals(CfnStackWaits.output(added, "Https"), onlyEgressRule(added).securityGroupRuleId());

        Stack removed = stack.update(template("", "", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), rules(removed));
    }

    @Test
    void rollingBackTheUpdateThatAddedTheFirstEgressRuleLeavesNone() {
        stack.create(template("", "", ""));

        Stack rolledBack = stack.update(template("",
                egress("Https", HTTPS) + CfnStackWaits.failingResourceAfter("Https"), ""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(), rules(rolledBack));
    }

    /** An all-traffic rule has no ports, so a template that names them still names the same rule. */
    @Test
    void updatingTheDescriptionKeepsTheRuleThatWasTakenOver() {
        String ports = ", \"FromPort\": 0, \"ToPort\": 0";
        Stack created = stack.create(template("", egress("AllTraffic", ALL_IPV4 + ports), ""));
        String ruleId = onlyEgressRule(created).securityGroupRuleId();

        Stack updated = stack.update(template("",
                egress("AllTraffic", ALL_IPV4.replace(DESCRIPTION, "changed") + ports), ""), "UPDATE_COMPLETE");

        SecurityGroupRule rule = onlyEgressRule(updated);
        assertEquals(ruleId, rule.securityGroupRuleId());
        assertEquals("changed", rule.description());
    }

    /** CloudFormation does not give the group its default rule back once a stack has taken it over. */
    @Test
    void removingTheEgressResourceRemovesTheRule() {
        stack.create(template("", egress("AllTraffic", ALL_IPV4), ""));

        Stack updated = stack.update(template("", "", ""), "UPDATE_COMPLETE");

        assertEquals(List.of(), rules(updated));
    }

    @Test
    void rollingBackTheUpdateThatAddedTheEgressResourceRemovesTheRule() {
        stack.create(template("", "", ""));

        Stack rolledBack = stack.update(template("",
                egress("AllTraffic", ALL_IPV4) + CfnStackWaits.failingResourceAfter("AllTraffic"), ""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(), rules(rolledBack));
    }

    @Test
    void replacingARuleWithTheDefaultDeletesItOnceTheUpdateCommits() {
        stack.create(template("", egress("Rule", HTTPS), ""));

        Stack updated = stack.update(template("", egress("Rule", ALL_IPV4), ref("Rule")), "UPDATE_COMPLETE");

        assertEquals(CfnStackWaits.output(updated, "Rule"), onlyEgressRule(updated).securityGroupRuleId());
    }

    @Test
    void rollingBackTheReplacementOfARuleWithTheDefaultKeepsTheRule() {
        Stack created = stack.create(template("", egress("Rule", HTTPS), ref("Rule")));
        String ruleId = CfnStackWaits.output(created, "Rule");
        SecurityGroupRule before = byId(rules(created)).get(ruleId);

        Stack rolledBack = stack.update(template("",
                egress("Rule", ALL_IPV4) + CfnStackWaits.failingResourceAfter("Rule"), ref("Rule")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of(ruleId, before), byId(rules(rolledBack)));
        assertEquals(ruleId, CfnStackWaits.output(rolledBack, "Rule"));
    }

    /** The replaced rule looks like the default and has no resource any more, but a rollback needs it back. */
    @Test
    void anotherRuleInTheUpdateKeepsAReplacedRuleForTheRollback() {
        Stack created = stack.create(template("", egress("Rule", UNDESCRIBED_ALL_IPV4), ref("Rule")));
        SecurityGroupRule before = onlyEgressRule(created);

        String httpsAfterRule = egress("Https", HTTPS).replace("\"Properties\"", "\"DependsOn\": \"Rule\", \"Properties\"");
        Stack rolledBack = stack.update(template("", egress("Rule", ALL_IPV6) + httpsAfterRule
                + CfnStackWaits.failingResourceAfter("Https"), ref("Rule")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, onlyEgressRule(rolledBack));
        assertEquals(before.securityGroupRuleId(), CfnStackWaits.output(rolledBack, "Rule"));
    }

    /** Without a description the taken-over rule looks like the default, but the old resource still holds it. */
    @Test
    void renamingTheResourceThatHoldsTheDefaultRuleIsStillADuplicate() {
        Stack created = stack.create(template("", egress("AllTraffic", UNDESCRIBED_ALL_IPV4), ""));
        SecurityGroupRule taken = onlyEgressRule(created);

        Stack rolledBack = stack.update(template("", egress("Renamed", UNDESCRIBED_ALL_IPV4), ""), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString(DUPLICATE));
        assertEquals(taken, onlyEgressRule(rolledBack));
    }

    @Test
    void aSecondResourceForTheDefaultRuleIsStillADuplicate() {
        Stack created = stack.create(template("", egress("AllTraffic", ALL_IPV4), ""));
        SecurityGroupRule taken = onlyEgressRule(created);

        Stack rolledBack = stack.update(template("",
                egress("AllTraffic", ALL_IPV4) + egress("Again", ALL_IPV4), ""), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString(DUPLICATE));
        assertEquals(taken, onlyEgressRule(rolledBack));
    }

    @Test
    void theDefaultRuleOfAGroupOutsideTheStackIsStillADuplicate() {
        String groupId = groupOutsideTheStack();
        List<SecurityGroupRule> before = rules(groupId);

        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name(),
                egressOnly(groupId, ALL_IPV4),
                "ROLLBACK_COMPLETE");
        cleanup.register(() -> CfnStackWaits.deleteStack(stack.name()));

        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString(DUPLICATE));
        assertEquals(before, rules(groupId));
    }

    /** Another stack may declare that rule, which this one cannot see. */
    @Test
    void theDefaultRuleOfAGroupOutsideTheStackStandsBesideASeparateRule() {
        String groupId = groupOutsideTheStack();
        SecurityGroupRule defaultRule = rules(groupId).getFirst();

        stack.create(egressOnly(groupId, HTTPS));

        Map<String, SecurityGroupRule> after = byId(rules(groupId));
        assertEquals(2, after.size(), () -> "rules: " + after);
        assertEquals(defaultRule, after.get(defaultRule.securityGroupRuleId()));
    }

    /** Turning {@code disableInlineRules} off moves the rules into the group and drops the resources. */
    @Test
    void rulesMovedIntoTheGroupOutliveTheirResources() {
        String ingress = resource("AWS::EC2::SecurityGroupIngress", "Https", HTTPS);
        Map<String, SecurityGroupRule> before = byId(rules(
                stack.create(template("", egress("AllTraffic", ALL_IPV4) + ingress, ""))));
        assertEquals(2, before.size());

        Stack updated = stack.update(template(
                ", \"SecurityGroupEgress\": [{" + ALL_IPV4 + "}], \"SecurityGroupIngress\": [{" + HTTPS + "}]",
                "", ""), "UPDATE_COMPLETE");

        assertEquals(before, byId(rules(updated)));

        Stack emptied = stack.update(template("", "", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), rules(emptied), "the group owns the rules now, so dropping them revokes them");
    }

    /** EC2 here keeps one record per declaration for a rule whose source is a group. */
    @Test
    void removingAnIngressResourceKeepsOnlyTheRuleTheGroupDeclaresInline() {
        String peer = "\"IpProtocol\": \"tcp\", \"FromPort\": 3306, \"ToPort\": 3306, \"SourceSecurityGroupName\": \"default\"";
        String inline = ", \"SecurityGroupIngress\": [{" + peer + "}]";
        Stack created = stack.create(template(inline,
                resource("AWS::EC2::SecurityGroupIngress", "Proxy", peer), ref("Proxy")));
        String proxyRule = CfnStackWaits.output(created, "Proxy");

        Stack updated = stack.update(template(inline, "", ""), "UPDATE_COMPLETE");

        List<SecurityGroupRule> ingress = rules(updated).stream().filter(rule -> !rule.isEgress()).toList();
        assertEquals(1, ingress.size(), () -> "rules: " + ingress);
        assertNotEquals(proxyRule, ingress.getFirst().securityGroupRuleId());
    }

    /** The {@code VpcId} property of a group in a new VPC with an IPv6 block, whose groups get a default rule for each family. */
    private String inIpv6Vpc() {
        String vpcId = stack.client(Ec2Client.builder())
                .createVpc(r -> r.cidrBlock("10.61.0.0/16").amazonProvidedIpv6CidrBlock(true)).vpc().vpcId();
        cleanup.register(() -> {
            try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
                client.deleteVpc(r -> r.vpcId(vpcId));
            }
        });
        return ", \"VpcId\": \"" + vpcId + "\"";
    }

    private String groupOutsideTheStack() {
        String groupId = stack.client(Ec2Client.builder())
                .createSecurityGroup(r -> r.groupName(stack.name()).description("outside")).groupId();
        cleanup.register(() -> {
            try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
                client.deleteSecurityGroup(r -> r.groupId(groupId));
            }
        });
        return groupId;
    }

    private static String egressOnly(String groupId, String rule) {
        return """
                {"Resources": {"Rule": {"Type": "AWS::EC2::SecurityGroupEgress",
                  "Properties": {"GroupId": "%s", %s}}}}""".formatted(groupId, rule);
    }

    private SecurityGroupRule onlyEgressRule(Stack current) {
        List<SecurityGroupRule> rules = rules(current);
        assertEquals(1, rules.size(), () -> "rules: " + rules);
        assertEquals(true, rules.getFirst().isEgress());
        return rules.getFirst();
    }

    private List<SecurityGroupRule> rules(Stack current) {
        return rules(CfnStackWaits.output(current, "GroupId"));
    }

    private List<SecurityGroupRule> rules(String groupId) {
        return stack.client(Ec2Client.builder()).describeSecurityGroupRules(r -> r.filters(
                filter -> filter.name("group-id").values(groupId))).securityGroupRules();
    }

    private Set<String> cidrs(Stack current) {
        return rules(current).stream().map(rule -> rule.cidrIpv4() != null ? rule.cidrIpv4() : rule.cidrIpv6())
                .collect(Collectors.toSet());
    }

    private static Map<String, SecurityGroupRule> byId(List<SecurityGroupRule> rules) {
        return rules.stream().collect(Collectors.toMap(SecurityGroupRule::securityGroupRuleId, Function.identity()));
    }

    private static String inlineEgress(String... rules) {
        return Stream.of(rules).map(rule -> "{" + rule + "}")
                .collect(Collectors.joining(", ", ", \"SecurityGroupEgress\": [", "]"));
    }

    private static String egress(String logicalId, String rule) {
        return resource("AWS::EC2::SecurityGroupEgress", logicalId, rule);
    }

    private static String resource(String type, String logicalId, String rule) {
        return """
                ,
                  "%s": {"Type": "%s", "Properties": {
                    "GroupId": {"Fn::GetAtt": ["Group", "GroupId"]}, %s}}""".formatted(logicalId, type, rule);
    }

    private static String ref(String logicalId) {
        return ", \"%s\": {\"Value\": {\"Ref\": \"%s\"}}".formatted(logicalId, logicalId);
    }

    private static String template(String groupProperties, String moreResources, String moreOutputs) {
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"GroupDescription": "cdk"%s}}%s
                },
                "Outputs": {"GroupId": {"Value": {"Fn::GetAtt": ["Group", "GroupId"]}}%s}}"""
                .formatted(groupProperties, moreResources, moreOutputs);
    }
}
