package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddPrefixListEntry;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.Ipv6Range;
import software.amazon.awssdk.services.ec2.model.PrefixListId;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class Ec2SecurityGroupRuleQuotaIntegrationTest {

    @Test
    void sixtyFirstIpv4IngressRuleFailsWithoutChangingTheGroup() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.85.0.0/16")).vpc().vpcId();
            String groupId = ec2.createSecurityGroup(r -> r.groupName("quota-" + UUID.randomUUID())
                    .description("rule quota regression").vpcId(vpcId)).groupId();
            try {
                List<IpRange> ranges = IntStream.range(0, 60)
                        .mapToObj(i -> IpRange.builder().cidrIp("10.0." + i + ".0/24").build()).toList();
                ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(
                        IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                                .ipRanges(ranges).build()));

                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId)
                                .ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(443)
                                        .toPort(443).ipRanges(IpRange.builder()
                                                .cidrIp("192.0.2.0/24").build()).build())));
                assertEquals(60, ec2.describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id")
                                .values(groupId))).securityGroupRules().stream().filter(rule -> !rule.isEgress()).count());
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void aBatchThatCrossesTheQuotaDoesNotStoreAnyRule() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.86.0.0/16")).vpc().vpcId();
            String groupId = createGroup(ec2, vpcId);
            try {
                authorizeCidrs(ec2, groupId, false, 0, 59);
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> authorizeCidrs(ec2, groupId, false, 60, 2));
                assertEquals(59, countRules(ec2, groupId, false));
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void outboundQuotaIncludesTheDefaultRule() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.87.0.0/16")).vpc().vpcId();
            String groupId = createGroup(ec2, vpcId);
            try {
                assertEquals(1, countRules(ec2, groupId, true));
                authorizeCidrs(ec2, groupId, true, 0, 59);
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> authorizeCidrs(ec2, groupId, true, 60, 1));
                assertEquals(60, countRules(ec2, groupId, true));
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void awsManagedPrefixListsUsePublishedWeights() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.88.0.0/16")).vpc().vpcId();
            String cloudFrontGroup = createGroup(ec2, vpcId);
            String s3Group = createGroup(ec2, vpcId);
            try {
                authorizeCidrs(ec2, cloudFrontGroup, false, 0, 5);
                authorizePrefixList(ec2, cloudFrontGroup, "pl-3b927c52");
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> authorizeCidrs(ec2, cloudFrontGroup, false, 6, 1));
                assertEquals(6, countRules(ec2, cloudFrontGroup, false));

                authorizeCidrs(ec2, s3Group, false, 0, 59);
                authorizePrefixList(ec2, s3Group, "pl-63a5400a");
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> authorizeCidrs(ec2, s3Group, false, 60, 1));
                assertEquals(60, countRules(ec2, s3Group, false));
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(cloudFrontGroup));
                ec2.deleteSecurityGroup(r -> r.groupId(s3Group));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void customerManagedPrefixListUsesMaxEntriesRatherThanCurrentEntryCount() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.89.0.0/16")).vpc().vpcId();
            String groupId = createGroup(ec2, vpcId);
            String listId = ec2.createManagedPrefixList(r -> r.prefixListName("quota-" + UUID.randomUUID())
                    .addressFamily("IPv4").maxEntries(20)
                    .entries(AddPrefixListEntry.builder().cidr("192.0.2.0/24").build()))
                    .prefixList().prefixListId();
            try {
                authorizeCidrs(ec2, groupId, false, 0, 40);
                authorizePrefixList(ec2, groupId, listId);
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> authorizeCidrs(ec2, groupId, false, 41, 1));
                assertEquals(41, countRules(ec2, groupId, false));
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
                ec2.deleteManagedPrefixList(r -> r.prefixListId(listId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void resizingAReferencedListCannotExceedTheGroupRuleQuota() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.92.0.0/16")).vpc().vpcId();
            String groupId = createGroup(ec2, vpcId);
            String listId = ec2.createManagedPrefixList(r -> r.prefixListName("quota-" + UUID.randomUUID())
                    .addressFamily("IPv4").maxEntries(20)
                    .entries(AddPrefixListEntry.builder().cidr("192.0.2.0/24").build()))
                    .prefixList().prefixListId();
            try {
                authorizeCidrs(ec2, groupId, false, 0, 40);
                authorizePrefixList(ec2, groupId, listId);
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> ec2.modifyManagedPrefixList(r -> r.prefixListId(listId).maxEntries(21)));
                assertEquals(20, ec2.describeManagedPrefixLists(r -> r.prefixListIds(listId))
                        .prefixLists().getFirst().maxEntries());
                assertEquals(41, countRules(ec2, groupId, false));
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
                ec2.deleteManagedPrefixList(r -> r.prefixListId(listId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void prefixListWeightCountsAgainstBothAddressFamilies() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.91.0.0/16")).vpc().vpcId();
            String groupId = createGroup(ec2, vpcId);
            try {
                List<Ipv6Range> ipv6 = IntStream.range(0, 60)
                        .mapToObj(i -> Ipv6Range.builder()
                                .cidrIpv6("2001:db8:" + Integer.toHexString(i) + "::/48").build()).toList();
                ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(
                        IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                                .ipv6Ranges(ipv6).build()));
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> authorizePrefixList(ec2, groupId, "pl-63a5400a"));
                assertEquals(60, countRules(ec2, groupId, false));
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void ipv4AndIpv6RulesHaveSeparateQuotaPools() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.90.0.0/16")).vpc().vpcId();
            String groupId = createGroup(ec2, vpcId);
            try {
                authorizeCidrs(ec2, groupId, false, 0, 60);
                List<Ipv6Range> ipv6 = IntStream.range(0, 60)
                        .mapToObj(i -> Ipv6Range.builder()
                                .cidrIpv6("2001:db8:" + Integer.toHexString(i) + "::/48").build()).toList();
                ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(
                        IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                                .ipv6Ranges(ipv6).build()));
                assertEquals(120, countRules(ec2, groupId, false));
                assertAwsError("RulesPerSecurityGroupLimitExceeded", 400,
                        () -> ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(
                                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                                        .ipv6Ranges(Ipv6Range.builder().cidrIpv6("2001:db8:3c::/48")
                                                .build()).build())));
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    private static String createGroup(Ec2Client ec2, String vpcId) {
        return ec2.createSecurityGroup(r -> r.groupName("quota-" + UUID.randomUUID())
                .description("rule quota regression").vpcId(vpcId)).groupId();
    }

    private static void authorizeCidrs(Ec2Client ec2, String groupId, boolean egress, int start, int count) {
        List<IpRange> ranges = IntStream.range(start, start + count)
                .mapToObj(i -> IpRange.builder().cidrIp("10.1." + i + ".0/24").build()).toList();
        IpPermission permission = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .ipRanges(ranges).build();
        if (egress) {
            ec2.authorizeSecurityGroupEgress(r -> r.groupId(groupId).ipPermissions(permission));
        } else {
            ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(permission));
        }
    }

    private static void authorizePrefixList(Ec2Client ec2, String groupId, String prefixListId) {
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .prefixListIds(PrefixListId.builder().prefixListId(prefixListId).build()).build()));
    }

    private static long countRules(Ec2Client ec2, String groupId, boolean egress) {
        return ec2.describeSecurityGroupRules(r -> r.filters(f -> f.name("group-id").values(groupId)))
                .securityGroupRules().stream().filter(rule -> rule.isEgress() == egress).count();
    }
}
