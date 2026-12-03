package io.floci.aws.services.ec2.net;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The routes of a VPC route table that a container on the VPC's network can be given: which table applies to a
 * subnet, and the address each route's instance or network interface target answers at. An EKS cluster's server
 * container and an EC2 instance get theirs from here.
 */
public final class VpcRoutes {

    private static final Logger LOG = Logger.getLogger(VpcRoutes.class);

    private VpcRoutes() {}

    /**
     * A route to program: traffic for {@code destinationCidrBlock} goes through {@code gatewayIp}, an address of the
     * instance {@code targetInstanceId} (the route's own target, or the instance its network interface is attached to).
     * A null {@code gatewayIp} is a blackhole: the target can't take the traffic, and AWS drops it.
     */
    public record Entry(String destinationCidrBlock, String gatewayIp, String targetInstanceId) {}

    public static boolean isValidIpv4Cidr(String cidr) {
        return cidr != null && !cidr.contains(" ") && Cidr4.parse(cidr.trim()).isPresent();
    }

    public static boolean isValidIpv4Address(String ip) {
        return ip != null && !ip.contains(" ") && Cidr4.parse(ip.trim() + "/32").isPresent();
    }

    /**
     * The tables that apply to {@code subnetIds}: each subnet's explicitly associated table, or the VPC's main table
     * for a subnet without one. With no subnets, the main table.
     */
    public static List<RouteTable> applicableTables(String vpcId, List<String> subnetIds,
            List<RouteTable> vpcRouteTables) {
        if (vpcId == null || vpcId.isBlank() || vpcRouteTables == null || vpcRouteTables.isEmpty()) {
            return List.of();
        }
        RouteTable mainTable = vpcRouteTables.stream()
                .filter(rt -> rt.getAssociations() != null
                        && rt.getAssociations().stream().anyMatch(RouteTableAssociation::isMain))
                .findFirst()
                .orElse(null);

        if (subnetIds == null || subnetIds.isEmpty()) {
            return mainTable != null ? List.of(mainTable) : List.of();
        }

        Set<RouteTable> result = new LinkedHashSet<>();
        for (String subnetId : subnetIds) {
            RouteTable explicit = vpcRouteTables.stream()
                    .filter(rt -> rt.getAssociations() != null && rt.getAssociations().stream()
                            .anyMatch(a -> !a.isMain() && subnetId.equals(a.getSubnetId())))
                    .findFirst()
                    .orElse(null);
            if (explicit != null) {
                result.add(explicit);
            } else if (mainTable != null) {
                result.add(mainTable);
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * The routes of {@code tables} whose target is an instance or a network interface, each with the address its
     * target answers at. The default route is left out: it is the container's way to Floci and the internet. A
     * route whose target can't be found or has no address is logged as one that can't be programmed for
     * {@code programmedFor} (for example {@code "EC2 instance i-1"}) and left out.
     *
     * @param accountId the account the targets are looked up in, or null for the caller's
     * @param region the tables' Region
     */
    public static List<Entry> resolve(String programmedFor, String accountId, String region,
            List<RouteTable> tables, Ec2Service ec2Service) {
        return resolve(programmedFor, accountId, region, tables, ec2Service, false);
    }

    /**
     * As above; with {@code blackholes}, a route whose target can't be found or has no address (an instance that is
     * gone, an interface that is detached) is returned as a blackhole, as AWS keeps it, not left out.
     */
    public static List<Entry> resolve(String programmedFor, String accountId, String region,
            List<RouteTable> tables, Ec2Service ec2Service, boolean blackholes) {
        if (tables == null || tables.isEmpty() || ec2Service == null) {
            return List.of();
        }
        Map<String, Entry> resolved = new LinkedHashMap<>();

        for (RouteTable table : tables) {
            if (table.getRoutes() == null) {
                continue;
            }
            for (Route route : table.getRoutes()) {
                String dest = route.getDestinationCidrBlock();
                if (dest == null || dest.isBlank() || "0.0.0.0/0".equals(dest) || "default".equalsIgnoreCase(dest)) {
                    continue;
                }
                if (!isValidIpv4Cidr(dest)) {
                    LOG.warnv("Cannot program route for {0}: invalid IPv4 CIDR destination {1}",
                            programmedFor, dest);
                    continue;
                }
                String gatewayIp = null;
                String targetInstanceId = null;
                if (isSet(route.getInstanceId())) {
                    Instance targetInst = accountId != null
                            ? ec2Service.findInstanceById(accountId, route.getInstanceId())
                            : ec2Service.findInstanceById(route.getInstanceId());
                    targetInstanceId = route.getInstanceId();
                    if (targetInst == null) {
                        if (blackhole(resolved, dest, targetInstanceId, blackholes)) {
                            continue;
                        }
                        LOG.warnv("Cannot program route {0} for {1}: target instance {2} not found",
                                dest, programmedFor, route.getInstanceId());
                        continue;
                    }
                    gatewayIp = instanceGatewayIp(targetInst);
                    if (!isSet(gatewayIp)) {
                        if (blackhole(resolved, dest, targetInstanceId, blackholes)) {
                            continue;
                        }
                        LOG.warnv("Cannot program route {0} for {1}: target instance {2} has no IP address",
                                dest, programmedFor, route.getInstanceId());
                        continue;
                    }
                } else if (isSet(route.getNetworkInterfaceId())) {
                    try {
                        NetworkInterface ni = ec2Service.describeNetworkInterfaces(accountId, region,
                                        List.of(route.getNetworkInterfaceId()), Map.<String, List<String>>of())
                                .networkInterfaces().stream().findFirst().orElse(null);
                        if (ni == null) {
                            if (blackhole(resolved, dest, null, blackholes)) {
                                continue;
                            }
                            LOG.warnv("Cannot program route {0} for {1}: target ENI {2} not found",
                                    dest, programmedFor, route.getNetworkInterfaceId());
                            continue;
                        }
                        gatewayIp = eniGatewayIp(ni, ec2Service, accountId);
                        targetInstanceId = ni.getAttachment() != null ? ni.getAttachment().getInstanceId() : null;
                        if (!isSet(gatewayIp)) {
                            if (blackhole(resolved, dest, targetInstanceId, blackholes)) {
                                continue;
                            }
                            LOG.warnv("Cannot program route {0} for {1}: target ENI {2} has no reachable IP address",
                                    dest, programmedFor, route.getNetworkInterfaceId());
                            continue;
                        }
                    } catch (AwsException e) {
                        if (blackhole(resolved, dest, null, blackholes)) {
                            continue;
                        }
                        LOG.warnv("Cannot program route {0} for {1}: target ENI {2} not found: {3}",
                                dest, programmedFor, route.getNetworkInterfaceId(), e.getMessage());
                        continue;
                    }
                }
                if (gatewayIp != null && isValidIpv4Address(gatewayIp)) {
                    String canonicalDest = Cidr4.parse(dest).map(Cidr4::toString).orElse(dest.trim());
                    resolved.put(canonicalDest, new Entry(canonicalDest, gatewayIp, targetInstanceId));
                } else if (gatewayIp != null) {
                    LOG.warnv("Cannot program route {0} for {1}: invalid gateway IP {2}",
                            dest, programmedFor, gatewayIp);
                }
            }
        }

        return new ArrayList<>(resolved.values());
    }

    /** Records {@code destination} as a blackhole when {@code blackholes} asks for them; whether it did. */
    private static boolean blackhole(Map<String, Entry> resolved, String destination, String targetInstanceId,
            boolean blackholes) {
        if (!blackholes) {
            return false;
        }
        String canonical = Cidr4.parse(destination).map(Cidr4::toString).orElse(destination.trim());
        resolved.put(canonical, new Entry(canonical, null, targetInstanceId));
        return true;
    }

    /** The address a route to {@code instance} goes through; none for an instance that is going away. */
    public static String instanceGatewayIp(Instance instance) {
        if (instance == null) {
            return null;
        }
        if (instance.getState() != null && isGoing(instance.getState().getName())) {
            return null;
        }
        if (isSet(instance.getContainerBridgeIp())) {
            return instance.getContainerBridgeIp();
        }
        if (isSet(instance.getPrivateIpAddress())) {
            return instance.getPrivateIpAddress();
        }
        return instance.getImdsSourceIp();
    }

    /** The address a route to the network interface {@code ni} goes through: its instance's, while attached. */
    public static String eniGatewayIp(NetworkInterface ni, Ec2Service ec2Service, String accountId) {
        if (ni == null) {
            return null;
        }
        // An unattached ENI has no reachable host container
        if (ni.getAttachment() == null
                || !isSet(ni.getAttachment().getInstanceId())
                || (ni.getAttachment().getStatus() != null && !"attached".equalsIgnoreCase(ni.getAttachment().getStatus()))) {
            return null;
        }
        String instanceId = ni.getAttachment().getInstanceId();
        Instance niInst = accountId != null
                ? ec2Service.findInstanceById(accountId, instanceId)
                : ec2Service.findInstanceById(instanceId);
        if (niInst == null) {
            return null;
        }
        if (niInst.getState() != null && isGoing(niInst.getState().getName())) {
            return null;
        }

        // When security-group enforcement is enabled, the target instance runs in a firewall
        // helper's network namespace and is not attached to the VPC network at the ENI's private IP.
        // In that case, or when VPC networking is disabled, the ENI's private IP is unreachable
        // on the VPC network and the instance's reachable gateway IP must be used.
        boolean vpcNetworkActive = ec2Service != null
                && ec2Service.isVpcNetworkEnabled()
                && !ec2Service.isSecurityGroupEnforcementEnabled();

        // Only the primary interface's address is assigned in Docker; a secondary one's exists in EC2's records only,
        // so a route to it goes through its instance's reachable address.
        if (vpcNetworkActive && isSet(ni.getPrivateIpAddress()) && ni.getAttachment().getDeviceIndex() == 0) {
            return ni.getPrivateIpAddress();
        }

        return instanceGatewayIp(niInst);
    }

    private static boolean isGoing(String state) {
        return "terminated".equalsIgnoreCase(state) || "shutting-down".equalsIgnoreCase(state);
    }

    private static boolean isSet(String s) {
        return s != null && !s.isBlank();
    }
}
