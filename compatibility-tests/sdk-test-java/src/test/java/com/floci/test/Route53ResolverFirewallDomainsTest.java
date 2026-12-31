package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.route53resolver.Route53ResolverClient;
import software.amazon.awssdk.services.route53resolver.model.FirewallDomainListStatus;
import software.amazon.awssdk.services.route53resolver.model.FirewallDomainUpdateOperation;
import software.amazon.awssdk.services.route53resolver.model.ListFirewallDomainsResponse;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Route 53 Resolver UpdateFirewallDomains and ListFirewallDomains")
class Route53ResolverFirewallDomainsTest {

    private static Route53ResolverClient resolver;
    private static String listId;

    @BeforeAll
    static void setup() {
        resolver = TestFixtures.route53ResolverClient();
        String name = "sdk-fdl-" + UUID.randomUUID().toString().substring(0, 8);
        listId = resolver.createFirewallDomainList(r -> r.creatorRequestId(name).name(name))
                .firewallDomainList().id();
    }

    @AfterAll
    static void cleanup() {
        if (resolver == null) {
            return;
        }
        try {
            if (listId != null) {
                resolver.deleteFirewallDomainList(r -> r.firewallDomainListId(listId));
            }
        } finally {
            resolver.close();
        }
    }

    @Test
    void addRemoveReplaceRoundTripAndPaging() {
        resolver.updateFirewallDomains(r -> r.firewallDomainListId(listId)
                .operation(FirewallDomainUpdateOperation.ADD)
                .domains("b.example.com", "A.example.com", "c.example.com"));
        assertThat(resolver.getFirewallDomainList(r -> r.firewallDomainListId(listId)).firewallDomainList()
                .domainCount()).isEqualTo(3);

        ListFirewallDomainsResponse first = resolver.listFirewallDomains(r -> r.firewallDomainListId(listId)
                .maxResults(2));
        assertThat(first.domains()).containsExactly("a.example.com.", "b.example.com.");
        assertThat(first.nextToken()).isNotBlank();
        assertThat(resolver.listFirewallDomains(r -> r.firewallDomainListId(listId).maxResults(2)
                .nextToken(first.nextToken())).domains()).containsExactly("c.example.com.");

        resolver.updateFirewallDomains(r -> r.firewallDomainListId(listId)
                .operation(FirewallDomainUpdateOperation.REMOVE).domains("b.example.com"));
        assertThat(resolver.listFirewallDomains(r -> r.firewallDomainListId(listId)).domains())
                .containsExactly("a.example.com.", "c.example.com.");

        resolver.updateFirewallDomains(r -> r.firewallDomainListId(listId)
                .operation(FirewallDomainUpdateOperation.REPLACE).domains("z.example.com"));
        assertThat(resolver.listFirewallDomains(r -> r.firewallDomainListId(listId)).domains())
                .containsExactly("z.example.com.");
        assertThat(resolver.getFirewallDomainList(r -> r.firewallDomainListId(listId))
                .firewallDomainList().status()).isEqualTo(FirewallDomainListStatus.COMPLETE);
    }
}
