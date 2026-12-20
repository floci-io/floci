package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityGroupNftCompilerTest {

    @Test
    void managedPeersAreCheckedBeforeDockerAddressCidrs() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(443);
        permission.setToPort(443);
        IpRange cidr = new IpRange();
        cidr.setCidrIp("10.0.0.0/16");
        permission.getIpRanges().add(cidr);
        IpRange broadTransport = new IpRange();
        broadTransport.setCidrIp("172.17.0.0/16");
        permission.getIpRanges().add(broadTransport);
        group.getIpPermissions().add(permission);

        SecurityGroupNftCompiler.Endpoint target = endpoint("eni-a", "10.0.0.2", "172.17.0.2", group);
        SecurityGroupNftCompiler.Endpoint allowed = endpoint("eni-b", "10.0.0.3", "172.17.0.3", group);
        SecurityGroupNftCompiler.Endpoint denied = endpoint("eni-c", "10.1.0.3", "172.17.0.4", group);
        String nft = SecurityGroupNftCompiler.compile(target, List.of(allowed, denied), Map.of());

        assertTrue(nft.contains("ip saddr 172.17.0.3 tcp dport 443 accept"));
        assertTrue(nft.indexOf("ip saddr 172.17.0.4 drop")
                < nft.indexOf("ip saddr 172.17.0.0/16 tcp dport 443 accept"));
    }

    @Test
    void icmpTypeAndCodeRepeatTheProtocolKeyword() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        // AWS maps IpPermission.FromPort to the ICMP type and ToPort to the ICMP code.
        IpPermission echo = new IpPermission();
        echo.setIpProtocol("icmp");
        echo.setFromPort(8);
        echo.setToPort(0);
        IpRange cidr = new IpRange();
        cidr.setCidrIp("10.0.0.0/16");
        echo.getIpRanges().add(cidr);
        group.getIpPermissions().add(echo);
        IpPermission anyIcmpv6 = new IpPermission();
        anyIcmpv6.setIpProtocol("icmpv6");
        anyIcmpv6.setFromPort(-1);
        anyIcmpv6.setToPort(-1);
        IpRange allV4 = new IpRange();
        allV4.setCidrIp("10.1.0.0/16");
        anyIcmpv6.getIpRanges().add(allV4);
        group.getIpPermissions().add(anyIcmpv6);

        String nft = SecurityGroupNftCompiler.compile(
                endpoint("eni-a", "10.0.0.2", "172.17.0.2", group), List.of(), Map.of());

        assertTrue(nft.contains("ip saddr 10.0.0.0/16 icmp type 8 icmp code 0 accept"));
        assertFalse(nft.contains("icmp type 8 code 0"));
        assertTrue(nft.contains("ip saddr 10.1.0.0/16 meta l4proto icmpv6 accept"));
    }

    @Test
    void vpcResolversStayReachableWhenTheGroupsAllowNoEgress() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");

        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of("172.18.0.2", "fd00::53"));

        assertTrue(nft.contains("egress ip daddr 172.18.0.2 udp dport 53 accept"));
        assertTrue(nft.contains("egress ip daddr 172.18.0.2 tcp dport 53 accept"));
        assertTrue(nft.contains("egress ip6 daddr fd00::53 udp dport 53 accept"));
        assertFalse(nft.contains("daddr 172.18.0.2 accept"), "only DNS is allowed to the resolver");
    }

    @Test
    void theEcsTaskMetadataEndpointStaysReachableOnItsOneListenerOnly() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");

        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of());

        assertTrue(nft.contains("add rule inet floci_sg egress ip daddr 169.254.170.2 tcp dport 80 accept\n"), nft);
        // An EKS node forwards the Pod Identity agent's address to Floci with NAT before this filter sees it.
        assertTrue(nft.contains("add rule inet floci_sg egress ct status dnat ct original ip daddr 169.254.170.23"
                + " ct original proto-dst 80 meta l4proto tcp accept\n"), nft);
        assertFalse(nft.contains("daddr 169.254.170.2 accept"), "only the endpoint's listener is allowed");
        assertFalse(nft.contains("saddr 169.254.170.2"), "replies ride the established rule; nothing opens ingress");
    }

    /** A group allowing tcp/443 from {@code cidrIpv6} only. */
    private static SecurityGroup ipv6Group(String cidrIpv6) {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(443);
        permission.setToPort(443);
        Ipv6Range range = new Ipv6Range();
        range.setCidrIpv6(cidrIpv6);
        permission.getIpv6Ranges().add(range);
        group.getIpPermissions().add(permission);
        return group;
    }

    private static SecurityGroupNftCompiler.Endpoint dualStack(String eni, String logical, List<String> logicalIpv6,
                                                               String transport, String transportIpv6,
                                                               SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1", "vpc-1", eni, logical, logicalIpv6,
                transport, transportIpv6, Set.of("sg-1"), List.of(group));
    }

    // Catches: a rule allowing a peer's IPv6 range never matching it, because only its IPv4 address was an identity.
    @Test
    void aRuleOnAnIpv6RangeMatchesThePeerOnItsIpv6Transport() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of("2600:1f18:0:a600::10"),
                "172.17.0.2", "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3",
                List.of("2600:1f18:0:a600::20", "2600:1f18:0:a600::21"), "172.17.0.3", "fd00:d0c::3", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());

        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 tcp dport 443 accept"));
        // An IPv6-only permission never admits the peer's IPv4 transport.
        assertFalse(nft.contains("ip saddr 172.17.0.3 tcp dport 443 accept"));
        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 drop"));
        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 drop"));
    }

    // Catches: a peer's IPv6 address paired with its IPv4 transport when its Docker network has no IPv6, which
    // would let IPv4 traffic through on a rule that only names an IPv6 range.
    @Test
    void aPeerWithoutAnIpv6TransportGetsNoIpv6Rule() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of(), "172.17.0.2", null,
                group);
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3", List.of("2600:1f18:0:a600::20"),
                "172.17.0.3", null, group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());

        assertFalse(nft.contains("172.17.0.3 tcp dport 443 accept"));
        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 drop"));
    }

    // Catches: an IPv4-only ENI on an IPv6-enabled Docker network sending on its helper's IPv6 address past the
    // managed-peer drop, straight into a broad IPv6 CIDR rule.
    @Test
    void aPeersIpv6TransportIsDroppedEvenWithoutAnIpv6Address() {
        SecurityGroup group = ipv6Group("::/0");
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of(), "172.17.0.2",
                "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint ipv4Only = dualStack("eni-b", "10.0.0.3", List.of(), "172.17.0.3",
                "fd00:d0c::3", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(ipv4Only), Map.of());

        assertTrue(nft.contains("ingress ip6 saddr fd00:d0c::3 drop"));
        assertTrue(nft.indexOf("ingress ip6 saddr fd00:d0c::3 drop")
                < nft.indexOf("ingress ip6 saddr ::/0 tcp dport 443 accept"));
    }

    // Catches: a group-reference ICMP rule written against a peer's IPv6 transport, which nftables refuses
    // ("ip6 saddr ... icmp type"), failing the whole policy.
    @Test
    void anIcmpGroupRuleIsWrittenOnlyForThePeersIpv4Identity() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission echo = new IpPermission();
        echo.setIpProtocol("icmp");
        echo.setFromPort(8);
        echo.setToPort(0);
        UserIdGroupPair self = new UserIdGroupPair();
        self.setGroupId("sg-1");
        echo.getUserIdGroupPairs().add(self);
        group.getIpPermissions().add(echo);
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of("2600:1f18:0:a600::10"),
                "172.17.0.2", "fd00:d0c::2", group);
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3", List.of("2600:1f18:0:a600::20"),
                "172.17.0.3", "fd00:d0c::3", group);

        String nft = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());

        assertTrue(nft.contains("ingress ip saddr 172.17.0.3 icmp type 8 icmp code 0 accept"));
        assertFalse(nft.contains("ip6 saddr fd00:d0c::3 icmp"));
    }

    // Catches: an address change leaving the endpoint's identity as it was registered.
    @Test
    void anEndpointTakesNewIpv6AddressesKeepingItsPolicy() {
        SecurityGroup group = ipv6Group("2600:1f18:0:a600::/64");
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-b", "10.0.0.3", List.of(), "172.17.0.3",
                "fd00:d0c::3", group);
        SecurityGroupNftCompiler.Endpoint target = dualStack("eni-a", "10.0.0.2", List.of(), "172.17.0.2",
                "fd00:d0c::2", group);

        String before = SecurityGroupNftCompiler.compile(target, List.of(peer), Map.of());
        String after = SecurityGroupNftCompiler.compile(target,
                List.of(peer.withIpv6Addresses(List.of("2600:1f18:0:a600::20"))), Map.of());

        assertFalse(before.contains("ip6 saddr fd00:d0c::3 tcp dport 443 accept"));
        assertTrue(after.contains("ip6 saddr fd00:d0c::3 tcp dport 443 accept"));
    }

    private static final String FORWARD_CHAIN =
            "add chain inet floci_sg forward { type filter hook forward priority -10; policy accept; }\n";

    /** The one forwarded link-local connection: an EKS worker's pod request that the node's forward rewrote. */
    private static final String FORWARD_POD_IDENTITY = "add rule inet floci_sg forward ct status dnat"
            + " ct original ip daddr 169.254.170.23 ct original proto-dst 80 meta l4proto tcp accept";

    /** Source, destination, and the original destination of a connection a NAT rule rewrote, for each range. */
    private static final List<String> FORWARD_DROPS = List.of(
            "add rule inet floci_sg forward ip saddr 169.254.0.0/16 drop",
            "add rule inet floci_sg forward ip daddr 169.254.0.0/16 drop",
            "add rule inet floci_sg forward ct original ip daddr 169.254.0.0/16 drop",
            "add rule inet floci_sg forward ip6 saddr fe80::/10 drop",
            "add rule inet floci_sg forward ip6 daddr fe80::/10 drop",
            "add rule inet floci_sg forward ct original ip6 daddr fe80::/10 drop",
            "add rule inet floci_sg forward ip6 saddr fd00:ec2::/32 drop",
            "add rule inet floci_sg forward ip6 daddr fd00:ec2::/32 drop",
            "add rule inet floci_sg forward ct original ip6 daddr fd00:ec2::/32 drop");

    /**
     * A security-group namespace never forwards a packet from or to a link-local address, whatever its groups allow:
     * a packet routed into it for one would otherwise leave it again for the Docker network.
     */
    @Test
    void aNamespaceDropsForwardedLinkLocalPacketsBeforeAnyWorkloadRuns() {
        String initial = SecurityGroupNftCompiler.initialRuleset();

        assertTrue(initial.contains(FORWARD_CHAIN), initial);
        assertEquals(forwardPolicy(), forwardRules(initial), initial);
    }

    @Test
    void everyPolicyDropsForwardedLinkLocalPacketsWhateverItsGroupsAllow() {
        SecurityGroup group = group();
        group.getIpPermissions().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        group.getIpPermissionsEgress().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group),
                List.of(), Map.of(), List.of("172.17.0.1"));

        // Declared again, for a namespace an earlier Floci set up without it, and flushed first, so a policy applied
        // again leaves one copy of each rule.
        assertTrue(nft.contains(FORWARD_CHAIN), nft);
        assertTrue(nft.indexOf("flush chain inet floci_sg forward\n") > nft.indexOf(FORWARD_CHAIN), nft);
        assertTrue(nft.indexOf("flush chain inet floci_sg forward\n") < nft.indexOf(FORWARD_POD_IDENTITY), nft);
        // The groups allow all traffic, and still no forward rule depends on them: the one accept is Floci's own.
        assertEquals(forwardPolicy(), forwardRules(nft), nft);
    }

    /**
     * On an EKS worker whose security groups are enforced, the node's forward rewrites its pods' requests for the Pod
     * Identity address to Floci's credentials endpoint in the firewall helper's namespace, and forwards them. Those
     * connections pass, their replies too, since the rule matches the connection: it comes before every drop.
     */
    @Test
    void anEnforcedWorkersPodIdentityRewriteIsForwarded() {
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-w", "10.0.0.9", "172.17.0.9", group()),
                List.of(), Map.of(), List.of("172.17.0.1"));

        List<String> forward = forwardRules(nft);
        assertEquals(FORWARD_POD_IDENTITY, forward.getFirst(), nft);
        assertEquals(1, forward.stream().filter(rule -> rule.endsWith(" accept")).count(), nft);
    }

    /**
     * Every other link-local destination is still dropped on the forward path: the accept takes only a connection a
     * NAT rule rewrote, only from the Pod Identity address's port 80 over TCP. A packet for that address that no rule
     * rewrote, another port of it, or any other link-local address meets the drops.
     */
    @Test
    void everyOtherLinkLocalDestinationIsStillDroppedOnTheForwardPath() {
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-w", "10.0.0.9", "172.17.0.9", group()),
                List.of(), Map.of(), List.of("172.17.0.1"));

        List<String> forward = forwardRules(nft);
        assertEquals(FORWARD_DROPS, forward.subList(1, forward.size()), nft);
        assertTrue(FORWARD_POD_IDENTITY.contains(" ct status dnat ")
                && FORWARD_POD_IDENTITY.contains(" ct original ip daddr 169.254.170.23 ")
                && FORWARD_POD_IDENTITY.contains(" ct original proto-dst 80 ")
                && FORWARD_POD_IDENTITY.contains(" meta l4proto tcp "), FORWARD_POD_IDENTITY);
    }

    /**
     * The Pod Identity address is exempt from the egress rules only for a connection a NAT rule rewrote, as an EKS
     * node's forward does. An instance with no forward that sends to the address is held to its groups' egress rules,
     * and here none allows it.
     */
    @Test
    void aRequestToThePodIdentityAddressThatNoNatRuleRewroteStaysUnderTheEgressRules() {
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", group()),
                List.of(), Map.of(), List.of());

        assertEquals(List.of("add rule inet floci_sg egress ct status dnat ct original ip daddr 169.254.170.23"
                        + " ct original proto-dst 80 meta l4proto tcp accept"),
                nft.lines().filter(rule -> rule.startsWith("add rule inet floci_sg egress ")
                        && rule.contains("169.254.170.23")).toList(), nft);
        // The group has no egress rule, so no other rule accepts a connection to the address that no rule rewrote.
        assertTrue(nft.lines().noneMatch(rule -> rule.startsWith("add rule inet floci_sg egress ip daddr 0.0.0.0/0")),
                nft);
    }

    /** The forward chain's rules: Floci's own Pod Identity rewrite, then the drops. */
    private static List<String> forwardPolicy() {
        List<String> rules = new ArrayList<>();
        rules.add(FORWARD_POD_IDENTITY);
        rules.addAll(FORWARD_DROPS);
        return rules;
    }

    private static List<String> forwardRules(String nft) {
        return nft.lines().filter(line -> line.startsWith("add rule inet floci_sg forward ")).toList();
    }

    /**
     * Each case compiles to the text pinned under {@code ec2/security-group-nft/}, byte for byte: the initial ruleset,
     * and policies of IPv4 rules, IPv6 rules, and both families with a peer, a prefix list and resolvers of each.
     */
    @ParameterizedTest
    @ValueSource(strings = {"initial", "ipv4", "ipv6", "mixed"})
    void aPolicyCompilesToItsPinnedText(String name) throws IOException {
        try (InputStream pinned = getClass().getResourceAsStream("/ec2/security-group-nft/" + name + ".nft")) {
            assertEquals(new String(pinned.readAllBytes(), StandardCharsets.UTF_8), pinnedCases().get(name));
        }
    }

    /** The rulesets {@link #aPolicyCompilesToItsPinnedText} pins, by name. */
    private static Map<String, String> pinnedCases() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("initial", SecurityGroupNftCompiler.initialRuleset());
        SecurityGroup v4 = group();
        v4.getIpPermissions().add(permission("tcp", 22, 22, List.of("10.0.0.0/8"), List.of()));
        v4.getIpPermissions().add(permission("icmp", -1, -1, List.of("0.0.0.0/0"), List.of()));
        v4.getIpPermissionsEgress().add(permission("-1", null, null, List.of("0.0.0.0/0"), List.of()));
        cases.put("ipv4", SecurityGroupNftCompiler.compile(endpoint("eni-4", "10.0.0.4", "172.17.0.4", v4),
                List.of(), Map.of(), List.of("172.17.0.1")));
        SecurityGroup v6 = group();
        v6.getIpPermissions().add(permission("tcp", 443, 443, List.of(), List.of("::/0")));
        v6.getIpPermissions().add(permission("icmpv6", -1, -1, List.of(), List.of("2600:1f18::/56")));
        v6.getIpPermissionsEgress().add(permission("-1", null, null, List.of(), List.of("::/0")));
        cases.put("ipv6", SecurityGroupNftCompiler.compile(dualStack("eni-6", "10.0.0.6", List.of("2600:1f18::6"),
                "172.17.0.6", "fd00:d0c::6", v6), List.of(), Map.of(), List.of("fd00:d0c::1")));
        SecurityGroup mixed = group();
        mixed.getIpPermissions().add(permission("udp", 53, 53, List.of("10.1.0.0/16"), List.of("fd00:1::/64")));
        IpPermission fromPeers = permission("tcp", 8080, 8090, List.of(), List.of());
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId("sg-1");
        pair.setUserId("000000000000");
        fromPeers.getUserIdGroupPairs().add(pair);
        mixed.getIpPermissions().add(fromPeers);
        IpPermission fromList = permission("tcp", 5432, 5432, List.of(), List.of());
        PrefixListId list = new PrefixListId();
        list.setPrefixListId("pl-1");
        fromList.getPrefixListIds().add(list);
        mixed.getIpPermissions().add(fromList);
        mixed.getIpPermissionsEgress().add(permission("tcp", 443, 443, List.of("0.0.0.0/0"), List.of("::/0")));
        SecurityGroupNftCompiler.Endpoint peer = dualStack("eni-p", "10.0.0.20", List.of("2600:1f18::20"),
                "172.17.0.20", "fd00:d0c::20", group());
        cases.put("mixed", SecurityGroupNftCompiler.compile(dualStack("eni-m", "10.0.0.30", List.of("2600:1f18::30"),
                "172.17.0.30", "fd00:d0c::30", mixed), List.of(peer),
                Map.of("pl-1", List.of("192.168.0.0/24", "fd00:3::/64")), List.of("172.17.0.1", "fd00:d0c::1")));
        return cases;
    }

    private static SecurityGroup group() {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        return group;
    }

    private static IpPermission permission(String protocol, Integer from, Integer to, List<String> ipv4,
                                           List<String> ipv6) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(protocol);
        permission.setFromPort(from);
        permission.setToPort(to);
        for (String cidr : ipv4) {
            IpRange range = new IpRange();
            range.setCidrIp(cidr);
            permission.getIpRanges().add(range);
        }
        for (String cidr : ipv6) {
            Ipv6Range range = new Ipv6Range();
            range.setCidrIpv6(cidr);
            permission.getIpv6Ranges().add(range);
        }
        return permission;
    }

    private static SecurityGroupNftCompiler.Endpoint endpoint(String eni, String logical,
                                                               String transport, SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1", "vpc-1",
                eni, logical, transport, Set.of("sg-1"), List.of(group));
    }
}
