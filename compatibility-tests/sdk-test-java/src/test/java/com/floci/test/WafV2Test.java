package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.services.wafv2.Wafv2Client;
import software.amazon.awssdk.services.wafv2.model.*;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * WAF v2 validated through the real AWS SDK v2 client: IP set + Web ACL lifecycle,
 * LockToken optimistic concurrency, resource association, and scope isolation.
 */
@DisplayName("WAF v2")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WafV2Test {

    private static Wafv2Client waf;
    private static String ipSetName;
    private static String aclName;
    private static String ipSetId;
    private static String ipSetArn;
    private static String aclId;
    private static String aclArn;
    private static String aclLockToken;

    private static final String API_RESOURCE_ARN =
            "arn:aws:apigateway:us-east-1::/restapis/floci-wafv2-sdk/stages/prod";

    @BeforeAll
    static void setup() {
        waf = TestFixtures.wafv2Client();
        ipSetName = TestFixtures.uniqueName("waf-ips");
        aclName = TestFixtures.uniqueName("waf-acl");
    }

    @AfterAll
    static void cleanup() {
        try {
            waf.disassociateWebACL(r -> r.resourceArn(API_RESOURCE_ARN));
        } catch (Exception ignored) {}
        try {
            String lock = waf.getWebACL(r -> r.name(aclName).scope(Scope.REGIONAL).id(aclId)).lockToken();
            waf.deleteWebACL(r -> r.name(aclName).scope(Scope.REGIONAL).id(aclId).lockToken(lock));
        } catch (Exception ignored) {}
        try {
            String lock = waf.getIPSet(r -> r.name(ipSetName).scope(Scope.REGIONAL).id(ipSetId)).lockToken();
            waf.deleteIPSet(r -> r.name(ipSetName).scope(Scope.REGIONAL).id(ipSetId).lockToken(lock));
        } catch (Exception ignored) {}
        waf.close();
    }

    @Test
    @Order(1)
    void createIpSet() {
        CreateIpSetResponse resp = waf.createIPSet(r -> r
                .name(ipSetName).scope(Scope.REGIONAL)
                .ipAddressVersion(IPAddressVersion.IPV4)
                .addresses("10.0.0.0/24", "192.168.0.0/16"));
        ipSetId = resp.summary().id();
        ipSetArn = resp.summary().arn();
        assertThat(ipSetId).isNotBlank();
        assertThat(resp.summary().lockToken()).isNotBlank();
    }

    @Test
    @Order(2)
    void duplicateIpSetFails() {
        assertThatThrownBy(() -> waf.createIPSet(r -> r
                .name(ipSetName).scope(Scope.REGIONAL)
                .ipAddressVersion(IPAddressVersion.IPV4)
                .addresses("10.0.0.0/24")))
                .isInstanceOf(WafDuplicateItemException.class);
    }

    @Test
    @Order(3)
    void createWebAcl() {
        Rule rule = Rule.builder()
                .name("iprule").priority(1)
                .statement(Statement.builder()
                        .ipSetReferenceStatement(IPSetReferenceStatement.builder().arn(ipSetArn).build())
                        .build())
                .action(RuleAction.builder().block(BlockAction.builder().build()).build())
                .visibilityConfig(VisibilityConfig.builder()
                        .sampledRequestsEnabled(true).cloudWatchMetricsEnabled(true).metricName("iprule").build())
                .build();

        CreateWebAclResponse resp = waf.createWebACL(r -> r
                .name(aclName).scope(Scope.REGIONAL)
                .defaultAction(DefaultAction.builder().allow(AllowAction.builder().build()).build())
                .visibilityConfig(VisibilityConfig.builder()
                        .sampledRequestsEnabled(true).cloudWatchMetricsEnabled(true).metricName("acl").build())
                .rules(rule));
        aclId = resp.summary().id();
        aclArn = resp.summary().arn();
        assertThat(aclId).isNotBlank();
        assertThat(aclArn).contains("regional/webacl");
    }

    @Test
    @Order(4)
    void getWebAcl() {
        GetWebAclResponse resp = waf.getWebACL(r -> r.name(aclName).scope(Scope.REGIONAL).id(aclId));
        assertThat(resp.webACL().name()).isEqualTo(aclName);
        assertThat(resp.webACL().rules()).hasSize(1);
        assertThat(resp.webACL().rules().get(0).statement().ipSetReferenceStatement().arn()).isEqualTo(ipSetArn);
        aclLockToken = resp.lockToken();
        assertThat(aclLockToken).isNotBlank();

        GetWebAclResponse byArn = waf.getWebACL(r -> r.arn(aclArn));
        assertThat(byArn.webACL()).isEqualTo(resp.webACL());
        assertThat(byArn.lockToken()).isEqualTo(aclLockToken);
    }

    @Test
    @Order(4)
    void getWebAclRejectsIpSetArn() {
        assertThatThrownBy(() -> waf.getWebACL(r -> r.arn(ipSetArn)))
                .isInstanceOfSatisfying(Wafv2Exception.class, error -> {
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.awsErrorDetails().errorCode()).isEqualTo("AccessDeniedException");
                    assertThat(error.awsErrorDetails().errorMessage())
                            .isEqualTo("Invalid ARN provided for GetWebACLRequest " + ipSetArn);
                });
    }

    @Test
    void getRuleGroupByArn() {
        String name = TestFixtures.uniqueName("waf-group");
        RuleGroupSummary group = waf.createRuleGroup(r -> r.name(name).scope(Scope.REGIONAL).capacity(10L)
                .visibilityConfig(v -> v.sampledRequestsEnabled(false).cloudWatchMetricsEnabled(false)
                        .metricName("group"))).summary();
        try {
            GetRuleGroupResponse byArn = waf.getRuleGroup(r -> r.arn(group.arn()));
            assertThat(byArn.ruleGroup().arn()).isEqualTo(group.arn());
            assertThat(byArn.ruleGroup().id()).isEqualTo(group.id());
            assertThat(byArn.lockToken()).isNotBlank();
        } finally {
            waf.deleteRuleGroup(r -> r.name(name).scope(Scope.REGIONAL).id(group.id()).lockToken(group.lockToken()));
        }
    }

    @Test
    @Order(5)
    void updateWebAclRotatesLockToken() {
        UpdateWebAclResponse resp = waf.updateWebACL(r -> r
                .name(aclName).scope(Scope.REGIONAL).id(aclId).lockToken(aclLockToken)
                .description("updated")
                .defaultAction(DefaultAction.builder().block(BlockAction.builder().build()).build())
                .visibilityConfig(VisibilityConfig.builder()
                        .sampledRequestsEnabled(true).cloudWatchMetricsEnabled(true).metricName("acl").build()));
        assertThat(resp.nextLockToken()).isNotBlank().isNotEqualTo(aclLockToken);
    }

    @Test
    @Order(6)
    void staleLockTokenFails() {
        assertThatThrownBy(() -> waf.updateWebACL(r -> r
                .name(aclName).scope(Scope.REGIONAL).id(aclId).lockToken(aclLockToken)
                .defaultAction(DefaultAction.builder().allow(AllowAction.builder().build()).build())
                .visibilityConfig(VisibilityConfig.builder()
                        .sampledRequestsEnabled(true).cloudWatchMetricsEnabled(true).metricName("acl").build())))
                .isInstanceOf(WafOptimisticLockException.class);
    }

    @Test
    @Order(7)
    void associateAndQuery() {
        waf.associateWebACL(r -> r.webACLArn(aclArn).resourceArn(API_RESOURCE_ARN));

        GetWebAclForResourceResponse forResource =
                waf.getWebACLForResource(r -> r.resourceArn(API_RESOURCE_ARN));
        assertThat(forResource.webACL().id()).isEqualTo(aclId);

        ListResourcesForWebAclResponse resources =
                waf.listResourcesForWebACL(r -> r.webACLArn(aclArn));
        assertThat(resources.resourceArns()).containsExactly(API_RESOURCE_ARN);
    }

    @Test
    @Order(8)
    void deleteWhileAssociatedFails() {
        String lock = waf.getWebACL(r -> r.name(aclName).scope(Scope.REGIONAL).id(aclId)).lockToken();
        assertThatThrownBy(() -> waf.deleteWebACL(r -> r
                .name(aclName).scope(Scope.REGIONAL).id(aclId).lockToken(lock)))
                .isInstanceOf(WafAssociatedItemException.class);
    }

    @Test
    @Order(9)
    void cloudfrontScopeIsolated() {
        Assumptions.assumeTrue(List.of("aws", "aws-cn").contains(TestFixtures.partition()),
                "the CLOUDFRONT scope exists only in the partitions that have CloudFront");
        waf.createIPSet(r -> r
                .name(ipSetName).scope(Scope.CLOUDFRONT)
                .ipAddressVersion(IPAddressVersion.IPV4)
                .addresses("172.16.0.0/12"));
        List<IPSetSummary> cf = waf.listIPSets(r -> r.scope(Scope.CLOUDFRONT)).ipSets();
        IPSetSummary found = cf.stream().filter(s -> s.name().equals(ipSetName)).findFirst().orElseThrow();
        assertThat(found.arn()).isNotEqualTo(ipSetArn).contains("global/ipset");

        // cleanup the cloudfront ip set
        String lock = waf.getIPSet(r -> r.name(ipSetName).scope(Scope.CLOUDFRONT).id(found.id())).lockToken();
        waf.deleteIPSet(r -> r.name(ipSetName).scope(Scope.CLOUDFRONT).id(found.id()).lockToken(lock));
    }

    @Test
    @Order(10)
    void teardown() {
        waf.disassociateWebACL(r -> r.resourceArn(API_RESOURCE_ARN));
        String lock = waf.getWebACL(r -> r.name(aclName).scope(Scope.REGIONAL).id(aclId)).lockToken();
        waf.deleteWebACL(r -> r.name(aclName).scope(Scope.REGIONAL).id(aclId).lockToken(lock));

        String ipLock = waf.getIPSet(r -> r.name(ipSetName).scope(Scope.REGIONAL).id(ipSetId)).lockToken();
        waf.deleteIPSet(r -> r.name(ipSetName).scope(Scope.REGIONAL).id(ipSetId).lockToken(ipLock));
    }

    @Test
    @Order(11)
    void getMissingWebAclThrows() {
        assertThatThrownBy(() -> waf.getWebACL(r -> r
                .name("nope").scope(Scope.REGIONAL).id("00000000-0000-0000-0000-000000000000")))
                .isInstanceOf(WafNonexistentItemException.class);
    }

    @Test
    @Order(12)
    void getWebAclReturnsDataProtectionConfig() {
        String name = TestFixtures.uniqueName("waf-dp");
        DataProtectionConfig protection = DataProtectionConfig.builder()
                .dataProtections(DataProtection.builder()
                        .field(FieldToProtect.builder()
                                .fieldType(FieldToProtectType.SINGLE_HEADER)
                                .fieldKeys("authorization")
                                .build())
                        .action(DataProtectionAction.HASH)
                        .build())
                .build();
        String id = waf.createWebACL(r -> r
                .name(name).scope(Scope.REGIONAL)
                .defaultAction(DefaultAction.builder().allow(AllowAction.builder().build()).build())
                .visibilityConfig(VisibilityConfig.builder()
                        .sampledRequestsEnabled(true).cloudWatchMetricsEnabled(true).metricName("dp").build())
                .dataProtectionConfig(protection)).summary().id();

        GetWebAclResponse resp = waf.getWebACL(r -> r.name(name).scope(Scope.REGIONAL).id(id));
        assertThat(resp.webACL().dataProtectionConfig()).isEqualTo(protection);

        waf.deleteWebACL(r -> r.name(name).scope(Scope.REGIONAL).id(id).lockToken(resp.lockToken()));
    }

    @Test
    @Order(13)
    void webAclKeepsEveryConfigurationMember() {
        String name = TestFixtures.uniqueName("waf-cfg");
        DefaultAction allow = DefaultAction.builder().allow(AllowAction.builder().build()).build();
        VisibilityConfig visibility = VisibilityConfig.builder()
                .sampledRequestsEnabled(true).cloudWatchMetricsEnabled(true).metricName("cfg").build();
        OnSourceDDoSProtectionConfig ddos = OnSourceDDoSProtectionConfig.builder()
                .albLowReputationMode(LowReputationMode.ALWAYS_ON).build();
        ApplicationConfig application = ApplicationConfig.builder()
                .attributes(ApplicationAttribute.builder().name("category").values("retail").build())
                .build();
        MonetizationConfig monetization = MonetizationConfig.builder()
                .currencyMode(CurrencyMode.TEST).build();
        AnalyticsConfig analytics = AnalyticsConfig.builder().mode(AnalyticsMode.CROSS_REGION).build();
        String id = waf.createWebACL(r -> r
                .name(name).scope(Scope.REGIONAL)
                .defaultAction(allow).visibilityConfig(visibility)
                .onSourceDDoSProtectionConfig(ddos)
                .applicationConfig(application)
                .monetizationConfig(monetization)
                .analyticsConfig(analytics)).summary().id();

        GetWebAclResponse created = waf.getWebACL(r -> r.name(name).scope(Scope.REGIONAL).id(id));
        assertThat(created.webACL().onSourceDDoSProtectionConfig()).isEqualTo(ddos);
        assertThat(created.webACL().applicationConfig()).isEqualTo(application);
        assertThat(created.webACL().monetizationConfig()).isEqualTo(monetization);
        assertThat(created.webACL().analyticsConfig()).isEqualTo(analytics);

        AnalyticsConfig disabled = AnalyticsConfig.builder().mode(AnalyticsMode.DISABLED).build();
        waf.updateWebACL(r -> r
                .name(name).scope(Scope.REGIONAL).id(id).lockToken(created.lockToken())
                .defaultAction(allow).visibilityConfig(visibility)
                .onSourceDDoSProtectionConfig(ddos)
                .monetizationConfig(monetization)
                .analyticsConfig(disabled));

        GetWebAclResponse updated = waf.getWebACL(r -> r.name(name).scope(Scope.REGIONAL).id(id));
        assertThat(updated.webACL().onSourceDDoSProtectionConfig()).isEqualTo(ddos);
        assertThat(updated.webACL().applicationConfig()).isEqualTo(application);
        assertThat(updated.webACL().monetizationConfig()).isEqualTo(monetization);
        assertThat(updated.webACL().analyticsConfig()).isEqualTo(disabled);

        waf.deleteWebACL(r -> r.name(name).scope(Scope.REGIONAL).id(id).lockToken(updated.lockToken()));
    }

    @Test
    @Order(14)
    void referencedResourcesCannotBeDeleted() {
        String name = TestFixtures.uniqueName("waf-in-use");
        VisibilityConfig visibility = VisibilityConfig.builder()
                .sampledRequestsEnabled(false).cloudWatchMetricsEnabled(false).metricName("in-use").build();
        IPSetSummary ips = waf.createIPSet(r -> r.name(name).scope(Scope.REGIONAL)
                .ipAddressVersion(IPAddressVersion.IPV4).addresses("192.0.2.0/24")).summary();
        RegexPatternSetSummary regex = waf.createRegexPatternSet(r -> r.name(name).scope(Scope.REGIONAL)
                .regularExpressionList(Regex.builder().regexString("^a").build())).summary();
        RuleGroupSummary group = waf.createRuleGroup(r -> r.name(name).scope(Scope.REGIONAL)
                .capacity(10L).visibilityConfig(visibility)).summary();
        Runnable deleteIps = () -> waf.deleteIPSet(r -> r
                .name(name).scope(Scope.REGIONAL).id(ips.id()).lockToken(ips.lockToken()));
        Runnable deleteRegex = () -> waf.deleteRegexPatternSet(r -> r
                .name(name).scope(Scope.REGIONAL).id(regex.id()).lockToken(regex.lockToken()));
        Runnable deleteGroup = () -> waf.deleteRuleGroup(r -> r
                .name(name).scope(Scope.REGIONAL).id(group.id()).lockToken(group.lockToken()));
        WebACLSummary acl = null;
        try {
            acl = waf.createWebACL(r -> r.name(name).scope(Scope.REGIONAL)
                    .defaultAction(DefaultAction.builder().allow(AllowAction.builder().build()).build())
                    .visibilityConfig(visibility)
                    .rules(
                            blockRule("ips", 0, visibility, Statement.builder()
                                    .ipSetReferenceStatement(s -> s.arn(ips.arn())).build()),
                            blockRule("regex", 1, visibility, Statement.builder()
                                    .regexPatternSetReferenceStatement(s -> s.arn(regex.arn())
                                            .fieldToMatch(f -> f.uriPath(u -> {}))
                                            .textTransformations(t -> t.priority(0)
                                                    .type(TextTransformationType.NONE)))
                                    .build()),
                            Rule.builder().name("group").priority(2).visibilityConfig(visibility)
                                    .overrideAction(o -> o.none(n -> {}))
                                    .statement(s -> s.ruleGroupReferenceStatement(g -> g.arn(group.arn())))
                                    .build()))
                    .summary();

            for (Runnable delete : List.of(deleteIps, deleteRegex, deleteGroup)) {
                assertThatThrownBy(delete::run).isInstanceOf(WafAssociatedItemException.class);
            }
        } finally {
            if (acl != null) {
                WebACLSummary created = acl;
                waf.deleteWebACL(r -> r
                        .name(name).scope(Scope.REGIONAL).id(created.id()).lockToken(created.lockToken()));
            }
            for (Runnable delete : List.of(deleteIps, deleteRegex, deleteGroup)) {
                try {
                    delete.run();
                } catch (WafNonexistentItemException ignored) {
                    // Already deleted by a delete that should have been refused; the assertion reports that.
                }
            }
        }
    }

    private static Rule blockRule(String name, int priority, VisibilityConfig visibility, Statement statement) {
        return Rule.builder().name(name).priority(priority).visibilityConfig(visibility)
                .action(a -> a.block(b -> {}))
                .statement(statement)
                .build();
    }
}
