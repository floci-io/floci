package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.route53resolver.Route53ResolverClient;
import software.amazon.awssdk.services.route53resolver.model.Filter;
import software.amazon.awssdk.services.route53resolver.model.ListResolverRulesResponse;
import software.amazon.awssdk.services.route53resolver.model.ResolverRule;
import software.amazon.awssdk.services.route53resolver.model.RuleTypeOption;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Route 53 Resolver ListResolverRules paging")
class Route53ResolverRulePagingTest {

    private static Route53ResolverClient resolver;
    private static final List<String> ruleIds = new ArrayList<>();

    @BeforeAll
    static void setup() {
        resolver = TestFixtures.route53ResolverClient();
    }

    @AfterAll
    static void cleanup() {
        if (resolver == null) {
            return;
        }
        for (String id : ruleIds) {
            try {
                resolver.deleteResolverRule(r -> r.resolverRuleId(id));
            } catch (RuntimeException e) {
                System.out.println("Route 53 Resolver cleanup skipped: " + e.getMessage());
            }
        }
        resolver.close();
    }

    @Test
    void maxResultsEndsAPageAndNextTokenResumesIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String name = "sdk-paging-" + i + "-" + suffix;
            names.add(name);
            ruleIds.add(resolver.createResolverRule(r -> r
                    .creatorRequestId(name)
                    .name(name)
                    .ruleType(RuleTypeOption.SYSTEM)
                    .domainName(name + ".example.com")).resolverRule().id());
        }
        Filter byName = Filter.builder().name("Name").values(names).build();

        ListResolverRulesResponse first = resolver.listResolverRules(r -> r.maxResults(2).filters(byName));
        assertThat(first.resolverRules()).hasSize(2);
        assertThat(first.nextToken()).isNotBlank();

        ListResolverRulesResponse second = resolver.listResolverRules(r -> r
                .maxResults(2).nextToken(first.nextToken()).filters(byName));
        assertThat(second.resolverRules()).hasSize(1);
        assertThat(second.nextToken()).isNull();

        List<String> seen = new ArrayList<>();
        first.resolverRules().stream().map(ResolverRule::id).forEach(seen::add);
        second.resolverRules().stream().map(ResolverRule::id).forEach(seen::add);
        assertThat(seen).containsExactlyInAnyOrderElementsOf(ruleIds);
    }
}
