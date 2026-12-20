package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A security-group namespace never forwards a packet from or to a link-local address, whatever its groups allow: a
 * packet routed into it for one would otherwise leave it again for the Docker network.
 */
class SecurityGroupLinkLocalForwardTest {

    private static final String FORWARD_CHAIN =
            "add chain inet floci_sg forward { type filter hook forward priority -10; policy accept; }\n";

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

    @Test
    void aNamespaceDropsForwardedLinkLocalPacketsBeforeAnyWorkloadRuns() {
        String initial = SecurityGroupNftCompiler.initialRuleset();

        assertTrue(initial.contains(FORWARD_CHAIN), initial);
        assertEquals(FORWARD_DROPS, forwardRules(initial), initial);
    }

    @Test
    void everyPolicyDropsForwardedLinkLocalPacketsWhateverItsGroupsAllow() {
        String nft = SecurityGroupNftCompiler.compile(endpoint("eni-a", "10.0.0.2", "172.17.0.2", allowingAll("vpc-1")),
                List.of(), Map.of(), List.of("172.17.0.1"));

        // Declared again, for a namespace an earlier Floci set up without it, and flushed first, so a policy applied
        // again leaves one copy of each rule.
        assertTrue(nft.contains(FORWARD_CHAIN), nft);
        assertTrue(nft.indexOf("flush chain inet floci_sg forward\n") > nft.indexOf(FORWARD_CHAIN), nft);
        assertTrue(nft.indexOf("flush chain inet floci_sg forward\n") < nft.indexOf(FORWARD_DROPS.get(0)), nft);
        // The groups allow all traffic, and still no forward rule accepts anything or depends on them.
        assertEquals(FORWARD_DROPS, forwardRules(nft), nft);
    }

    private static List<String> forwardRules(String nft) {
        return nft.lines().filter(line -> line.startsWith("add rule inet floci_sg forward ")).toList();
    }

    /** A group of {@code vpcId} that allows all traffic in and out, from and to anywhere. */
    private static SecurityGroup allowingAll(String vpcId) {
        SecurityGroup group = new SecurityGroup();
        group.setVpcId(vpcId);
        group.setOwnerId("000000000000");
        IpPermission all = new IpPermission();
        all.setIpProtocol("-1");
        IpRange anywhere = new IpRange();
        anywhere.setCidrIp("0.0.0.0/0");
        all.getIpRanges().add(anywhere);
        group.getIpPermissions().add(all);
        group.getIpPermissionsEgress().add(all);
        return group;
    }

    private static SecurityGroupNftCompiler.Endpoint endpoint(String eni, String logical, String transport,
                                                              SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1", "vpc-1", eni, logical, transport,
                Set.of("sg-1"), List.of(group));
    }
}
