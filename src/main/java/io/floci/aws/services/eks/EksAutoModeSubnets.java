package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2Service;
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
        Set<String> zones = new LinkedHashSet<>();
        List<String> selected = new ArrayList<>();
        for (String id : candidates) {
            Subnet subnet = byId.get(id);
            if (subnet == null || subnet.getAvailabilityZone() == null || !hasRoleTag(subnet, role)) {
                continue;
            }
            if (zones.add(subnet.getAvailabilityZone())) {
                selected.add(id);
            }
        }
        return List.copyOf(selected);
    }

    private static boolean hasRoleTag(Subnet subnet, String role) {
        return subnet.getTags() != null && subnet.getTags().stream().anyMatch(tag -> tag != null
                && role.equals(tag.getKey()) && ("1".equals(tag.getValue()) || "".equals(tag.getValue())));
    }
}
