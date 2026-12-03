package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.eks.model.Cluster;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

public final class EksVpcRouteProgramming {

    private EksVpcRouteProgramming() {}

    public record VpcRouteEntry(String destinationCidrBlock, String gatewayIp) {}

    public static boolean isValidIpv4Cidr(String cidr) {
        return VpcRoutes.isValidIpv4Cidr(cidr);
    }

    public static boolean isValidIpv4Address(String ip) {
        return VpcRoutes.isValidIpv4Address(ip);
    }

    public static Optional<String[]> buildRoutingCommand(List<VpcRouteEntry> routes) {
        return buildRoutingCommand(routes, Collections.emptyList());
    }

    public static Optional<String[]> buildRoutingCommand(List<VpcRouteEntry> routesToApply,
                                                         Collection<String> routesToDelete) {
        boolean hasApply = routesToApply != null && !routesToApply.isEmpty();
        boolean hasDelete = routesToDelete != null && !routesToDelete.isEmpty();
        if (!hasApply && !hasDelete) {
            return Optional.empty();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("set -eu\n");
        sb.append("IP=$(command -v ip 2>/dev/null || command -v /sbin/ip 2>/dev/null || command -v /bin/ip 2>/dev/null || true)\n");
        sb.append("if [ -z \"$IP\" ]; then\n");
        sb.append("  echo 'ip command not found in container' >&2\n");
        sb.append("  exit 1\n");
        sb.append("fi\n");

        boolean actionAdded = false;
        if (hasDelete) {
            for (String dest : routesToDelete) {
                if (isValidIpv4Cidr(dest)) {
                    sb.append("if [ -n \"$($IP route show \"").append(dest).append("\" 2>/dev/null)\" ]; then\n");
                    sb.append("  $IP route del \"").append(dest).append("\"\n");
                    sb.append("fi\n");
                    actionAdded = true;
                }
            }
        }

        if (hasApply) {
            for (VpcRouteEntry entry : routesToApply) {
                if (entry != null && isValidIpv4Cidr(entry.destinationCidrBlock())
                        && isValidIpv4Address(entry.gatewayIp())) {
                    sb.append("$IP route replace \"").append(entry.destinationCidrBlock())
                      .append("\" via \"").append(entry.gatewayIp()).append("\"\n");
                    actionAdded = true;
                }
            }
        }

        if (!actionAdded) {
            return Optional.empty();
        }

        sb.append("mkdir -p /run\n");
        sb.append("cat << 'EOF' > /run/floci-vpc-routes.txt\n");
        if (hasApply) {
            for (VpcRouteEntry entry : routesToApply) {
                if (entry != null && isValidIpv4Cidr(entry.destinationCidrBlock())
                        && isValidIpv4Address(entry.gatewayIp())) {
                    sb.append(entry.destinationCidrBlock()).append("\n");
                }
            }
        }
        sb.append("EOF\n");

        return Optional.of(new String[]{"sh", "-c", sb.toString().trim()});
    }

    public static List<RouteTable> findApplicableRouteTables(String vpcId, List<String> subnetIds, List<RouteTable> vpcRouteTables) {
        return VpcRoutes.applicableTables(vpcId, subnetIds, vpcRouteTables);
    }

    /** {@code region} is the cluster's own, as {@code EksClusterManager.clusterRegion} resolves it. */
    public static List<VpcRouteEntry> resolveProgrammableRoutes(Cluster cluster, String region,
            List<RouteTable> applicableTables, Ec2Service ec2Service) {
        if (cluster == null) {
            return List.of();
        }
        return VpcRoutes.resolve("EKS cluster " + cluster.getName(), clusterAccountId(cluster), region,
                        applicableTables, ec2Service).stream()
                .map(entry -> new VpcRouteEntry(entry.destinationCidrBlock(), entry.gatewayIp()))
                .toList();
    }

    private static String clusterAccountId(Cluster cluster) {
        if (cluster == null) {
            return null;
        }
        if (isSet(cluster.getAccountId())) {
            return cluster.getAccountId();
        }
        String accountId = AwsArnUtils.accountOrDefault(cluster.getArn(), null);
        return isSet(accountId) ? accountId : null;
    }

    private static boolean isSet(String s) {
        return s != null && !s.isBlank();
    }
}
