package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.eks.model.Cluster;

import java.util.Collection;
import java.util.List;

public final class EksVpcRouteProgramming {

    private EksVpcRouteProgramming() {}

    /**
     * A route through {@code gatewayIp}; with {@code tunnel}, a VPC peering connection's router, reached over IP-in-IP
     * ({@link VpcRoutes.Entry#tunnel}).
     */
    public record VpcRouteEntry(String destinationCidrBlock, String gatewayIp, boolean tunnel) {

        /** A route through an instance or a network interface. */
        public VpcRouteEntry(String destinationCidrBlock, String gatewayIp) {
            this(destinationCidrBlock, gatewayIp, false);
        }
    }

    public static boolean isValidIpv4Cidr(String cidr) {
        return VpcRoutes.isValidIpv4Cidr(cidr);
    }

    public static boolean isValidIpv4Address(String ip) {
        return VpcRoutes.isValidIpv4Address(ip);
    }

    /**
     * Where an earlier Floci recorded the routes it set in the server container. Those carry the kernel's protocol,
     * not {@link VpcRoutes#ROUTE_PROTOCOL}, so {@link #script} deletes them once by this record.
     */
    public static final String LEGACY_ROUTES_FILE = "/run/floci-vpc-routes.txt";

    /**
     * The {@code sh} script that brings the server container's namespace to {@code routes}: {@link VpcRoutes#script},
     * which leaves out a route covering an address in {@code flociHosts} or the default gateway, after deleting
     * {@code legacyRoutes}, the destinations an earlier Floci listed in {@link #LEGACY_ROUTES_FILE}.
     */
    public static String script(List<VpcRouteEntry> routes, Collection<String> legacyRoutes,
            Collection<String> flociHosts) {
        return script(routes, legacyRoutes, flociHosts, List.of());
    }

    /** As above; a name of {@code flociHostsIfResolvable} is guarded only when it resolves in the namespace. */
    public static String script(List<VpcRouteEntry> routes, Collection<String> legacyRoutes,
            Collection<String> flociHosts, Collection<String> flociHostsIfResolvable) {
        StringBuilder script = new StringBuilder();
        for (String destination : legacyRoutes) {
            Cidr4.parse(destination.trim()).ifPresent(cidr -> script.append("ip route del ").append(cidr)
                    .append(" proto boot 2>/dev/null || true\n"));
        }
        return script.append(VpcRoutes.script(scriptEntries(routes), flociHosts, flociHostsIfResolvable)).toString();
    }

    /** {@code routes} as {@link VpcRoutes#script} takes them. */
    static List<VpcRoutes.Entry> scriptEntries(List<VpcRouteEntry> routes) {
        return routes.stream()
                .map(route -> new VpcRoutes.Entry(route.destinationCidrBlock(), route.gatewayIp(), null, route.tunnel()))
                .toList();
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
                .filter(entry -> VpcRoutes.notLinkLocal("EKS cluster " + cluster.getName(), entry))
                .map(entry -> new VpcRouteEntry(entry.destinationCidrBlock(), entry.gatewayIp(), entry.tunnel()))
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
