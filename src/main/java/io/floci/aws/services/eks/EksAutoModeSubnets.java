package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.eks.model.Cluster;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Chooses the cluster subnets EKS Auto Mode uses for a load balancer's scheme. */
final class EksAutoModeSubnets {

    private EksAutoModeSubnets() {}

    static List<String> forScheme(Ec2Service ec2, Cluster cluster, String region, String scheme) {
        if (cluster.getResourcesVpcConfig() == null || cluster.getResourcesVpcConfig().getSubnetIds() == null) {
            return List.of();
        }
        List<String> candidates = cluster.getResourcesVpcConfig().getSubnetIds();
        String role = "internet-facing".equals(scheme)
                ? "kubernetes.io/role/elb" : "kubernetes.io/role/internal-elb";
        Map<String, Subnet> byId = new HashMap<>();
        for (Subnet subnet : ec2.subnetMetadata(region, candidates)) {
            byId.put(subnet.getSubnetId(), subnet);
        }
        boolean tagged = byId.values().stream().anyMatch(subnet -> hasRoleTag(subnet, "kubernetes.io/role/elb")
                || hasRoleTag(subnet, "kubernetes.io/role/internal-elb"));
        Map<String, RouteTable> routeTables = tagged ? Map.of() : routeTables(ec2, cluster, region, candidates);
        Set<String> zones = new LinkedHashSet<>();
        List<String> selected = new ArrayList<>();
        for (String id : candidates) {
            Subnet subnet = byId.get(id);
            if (subnet == null || subnet.getAvailabilityZone() == null
                    || (tagged ? !hasRoleTag(subnet, role)
                            : !matchesScheme(routeTables.get(id), scheme))) {
                continue;
            }
            if (zones.add(subnet.getAvailabilityZone())) {
                selected.add(id);
            }
        }
        return List.copyOf(selected);
    }

    private static Map<String, RouteTable> routeTables(Ec2Service ec2, Cluster cluster, String region,
                                                       List<String> candidates) {
        String vpcId = cluster.getResourcesVpcConfig().getVpcId();
        if (vpcId == null || vpcId.isBlank()) {
            return Map.of();
        }
        String accountId = cluster.getAccountId();
        if (accountId == null || accountId.isBlank()) {
            accountId = AwsArnUtils.accountOrDefault(cluster.getArn(), null);
        }
        List<RouteTable> tables = ec2.describeRouteTables(accountId, region, List.of(),
                Map.of("vpc-id", List.of(vpcId)));
        RouteTable main = tables.stream().filter(table -> vpcId.equals(table.getVpcId())
                && table.getAssociations() != null
                && table.getAssociations().stream().anyMatch(RouteTableAssociation::isMain)).findFirst().orElse(null);
        Map<String, RouteTable> bySubnet = new HashMap<>();
        for (String id : candidates) {
            RouteTable explicit = tables.stream().filter(table -> vpcId.equals(table.getVpcId())
                    && table.getAssociations() != null && table.getAssociations().stream()
                            .anyMatch(association -> !association.isMain() && id.equals(association.getSubnetId())))
                    .findFirst().orElse(null);
            if (explicit != null) {
                bySubnet.put(id, explicit);
            } else if (main != null) {
                bySubnet.put(id, main);
            }
        }
        return bySubnet;
    }

    private static boolean matchesScheme(RouteTable table, String scheme) {
        if (table == null || table.getRoutes() == null) {
            return false;
        }
        boolean publicSubnet = table.getRoutes().stream().anyMatch(route -> route.getGatewayId() != null
                && route.getGatewayId().startsWith("igw-") && "active".equalsIgnoreCase(route.getState()));
        return publicSubnet == "internet-facing".equals(scheme);
    }

    private static boolean hasRoleTag(Subnet subnet, String role) {
        return subnet.getTags() != null && subnet.getTags().stream().anyMatch(tag -> tag != null
                && role.equals(tag.getKey()) && ("1".equals(tag.getValue()) || "".equals(tag.getValue())));
    }
}
