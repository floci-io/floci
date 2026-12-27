package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;

/**
 * The provider side of AWS PrivateLink: VPC endpoint service configurations and the principals
 * allowed to connect to them. A configuration registry: no traffic is forwarded, endpoint
 * connections are not tracked, and the allowed principals are recorded but not enforced.
 */
@ApplicationScoped
public class Ec2PrivateLinkService {

    private static final String SERVICE_ID_PREFIX = "vpce-svc-";
    private static final String PERMISSION_ID_PREFIX = "vpce-svc-perm-";
    private static final String DEFAULT_SERVICE_NAME_PREFIX = "com.amazonaws.vpce";
    private static final Set<String> IP_ADDRESS_TYPES = Set.of("ipv4", "ipv6");

    private final StorageBackend<String, VpcEndpointServiceConfiguration> configurations;
    private final Ec2Service ec2;
    private final ElbV2Service loadBalancing;

    @Inject
    public Ec2PrivateLinkService(StorageFactory storageFactory, Ec2Service ec2, ElbV2Service loadBalancing) {
        this(storageFactory.create("ec2", "ec2-vpc-endpoint-services.json",
                new TypeReference<Map<String, VpcEndpointServiceConfiguration>>() {}), ec2, loadBalancing);
    }

    Ec2PrivateLinkService(StorageBackend<String, VpcEndpointServiceConfiguration> configurations, Ec2Service ec2,
                          ElbV2Service loadBalancing) {
        this.configurations = configurations;
        this.ec2 = ec2;
        this.loadBalancing = loadBalancing;
    }

    /** What CreateVpcEndpointServiceConfiguration takes; absent members take AWS's defaults. */
    public record CreateRequest(Boolean acceptanceRequired, String privateDnsName,
                                List<String> networkLoadBalancerArns, List<String> gatewayLoadBalancerArns,
                                List<String> supportedIpAddressTypes, List<String> supportedRegions,
                                String clientToken) {}

    /** What ModifyVpcEndpointServiceConfiguration changes; absent members stay as they are. */
    public record Change(Boolean acceptanceRequired, String privateDnsName, boolean removePrivateDnsName,
                         List<String> addNetworkLoadBalancerArns, List<String> removeNetworkLoadBalancerArns,
                         List<String> addGatewayLoadBalancerArns, List<String> removeGatewayLoadBalancerArns,
                         List<String> addSupportedIpAddressTypes, List<String> removeSupportedIpAddressTypes,
                         List<String> addSupportedRegions, List<String> removeSupportedRegions) {}

    public synchronized VpcEndpointServiceConfiguration create(String region, CreateRequest request, List<Tag> tags) {
        Optional<VpcEndpointServiceConfiguration> replay = Ec2ClientTokens.replay(request.clientToken(),
                () -> all(region).stream(), VpcEndpointServiceConfiguration::clientToken);
        if (replay.isPresent()) {
            return replay.get();
        }
        requireLoadBalancers(region, request.networkLoadBalancerArns(), request.gatewayLoadBalancerArns());
        List<String> ipAddressTypes = request.supportedIpAddressTypes().isEmpty()
                ? List.of("ipv4") : request.supportedIpAddressTypes();
        requireIpAddressTypes(ipAddressTypes);
        List<String> regions = request.supportedRegions().isEmpty() ? List.of(region) : request.supportedRegions();

        String serviceId = newServiceId();
        VpcEndpointServiceConfiguration created = new VpcEndpointServiceConfiguration(serviceId,
                !Boolean.FALSE.equals(request.acceptanceRequired()),
                List.copyOf(request.networkLoadBalancerArns()), List.copyOf(request.gatewayLoadBalancerArns()),
                List.copyOf(ipAddressTypes), List.copyOf(regions), request.privateDnsName(),
                verificationName(request.privateDnsName()), verificationValue(request.privateDnsName()),
                Map.of(), request.clientToken(), Instant.now());
        // Tagged first, so a refused tag leaves no service behind.
        if (!tags.isEmpty()) {
            ec2.createTags(region, List.of(serviceId), tags);
        }
        configurations.put(key(region, serviceId), created);
        return created;
    }

    /** All services of the region, or the named ones; an id that names nothing fails the call. */
    public List<VpcEndpointServiceConfiguration> describe(String region, List<String> serviceIds) {
        if (serviceIds.isEmpty()) {
            return all(region);
        }
        return serviceIds.stream().map(id -> require(region, id)).toList();
    }

    public VpcEndpointServiceConfiguration require(String region, String serviceId) {
        return find(region, serviceId).orElseThrow(() -> notFound(serviceId));
    }

    /** The principals DescribeVpcEndpointServicePermissions lists; AWS words its not-found differently. */
    Map<String, String> allowedPrincipals(String region, String serviceId) {
        return find(region, serviceId)
                .orElseThrow(() -> new AwsException("InvalidVpcEndpointServiceId.NotFound",
                        "The vpc-endpoint-service ID '" + serviceId + "' does not exist", 400))
                .allowedPrincipals();
    }

    private Optional<VpcEndpointServiceConfiguration> find(String region, String serviceId) {
        if (serviceId == null || serviceId.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter ServiceId", 400);
        }
        return configurations.get(key(region, serviceId));
    }

    public synchronized void modify(String region, String serviceId, Change change) {
        VpcEndpointServiceConfiguration current = require(region, serviceId);
        List<String> networkArns = apply(current.networkLoadBalancerArns(), change.addNetworkLoadBalancerArns(),
                change.removeNetworkLoadBalancerArns());
        List<String> gatewayArns = apply(current.gatewayLoadBalancerArns(), change.addGatewayLoadBalancerArns(),
                change.removeGatewayLoadBalancerArns());
        // Only the added ARNs are looked up, so a service whose load balancer was deleted can still be changed.
        requireOneKind(networkArns, gatewayArns);
        change.addNetworkLoadBalancerArns().forEach(arn -> requireLoadBalancer(region, arn, "network"));
        change.addGatewayLoadBalancerArns().forEach(arn -> requireLoadBalancer(region, arn, "gateway"));
        List<String> ipAddressTypes = apply(current.supportedIpAddressTypes(), change.addSupportedIpAddressTypes(),
                change.removeSupportedIpAddressTypes());
        if (ipAddressTypes.isEmpty()) {
            throw invalid("At least one supported IP address type is required.");
        }
        requireIpAddressTypes(ipAddressTypes);

        String privateDnsName = current.privateDnsName();
        String verificationName = current.privateDnsVerificationName();
        String verificationValue = current.privateDnsVerificationValue();
        if (change.removePrivateDnsName()) {
            privateDnsName = null;
            verificationName = null;
            verificationValue = null;
        } else if (change.privateDnsName() != null && !Objects.equals(change.privateDnsName(), privateDnsName)) {
            privateDnsName = change.privateDnsName();
            verificationName = verificationName(privateDnsName);
            verificationValue = verificationValue(privateDnsName);
        }
        configurations.put(key(region, serviceId), new VpcEndpointServiceConfiguration(serviceId,
                change.acceptanceRequired() != null ? change.acceptanceRequired() : current.acceptanceRequired(),
                networkArns, gatewayArns, ipAddressTypes,
                apply(current.supportedRegions(), change.addSupportedRegions(), change.removeSupportedRegions()),
                privateDnsName, verificationName, verificationValue, current.allowedPrincipals(),
                current.clientToken(), current.creationTime()));
    }

    /** Deletes what it can and returns the ids that name no service. */
    public synchronized List<String> delete(String region, List<String> serviceIds) {
        if (serviceIds.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter ServiceIds", 400);
        }
        List<String> missing = new ArrayList<>();
        for (String serviceId : serviceIds) {
            if (configurations.get(key(region, serviceId)).isEmpty()) {
                missing.add(serviceId);
                continue;
            }
            ec2.deleteTags(region, List.of(serviceId), List.of());
            configurations.delete(key(region, serviceId));
        }
        return missing;
    }

    /** Adds and removes allowed principals and returns the added ones with their permission ids. */
    public synchronized Map<String, String> modifyPermissions(String region, String serviceId,
                                                              List<String> add, List<String> remove) {
        VpcEndpointServiceConfiguration current = require(region, serviceId);
        add.forEach(Ec2PrivateLinkService::principalType);
        Map<String, String> principals = new LinkedHashMap<>(current.allowedPrincipals());
        remove.forEach(principals::remove);
        Map<String, String> added = new LinkedHashMap<>();
        for (String principal : add) {
            if (!principals.containsKey(principal)) {
                String permissionId = PERMISSION_ID_PREFIX + randomHex(17);
                principals.put(principal, permissionId);
                added.put(principal, permissionId);
            }
        }
        configurations.put(key(region, serviceId), new VpcEndpointServiceConfiguration(serviceId,
                current.acceptanceRequired(), current.networkLoadBalancerArns(), current.gatewayLoadBalancerArns(),
                current.supportedIpAddressTypes(), current.supportedRegions(), current.privateDnsName(),
                current.privateDnsVerificationName(), current.privateDnsVerificationValue(),
                Collections.unmodifiableMap(principals), current.clientToken(), current.creationTime()));
        return added;
    }

    static String principalType(String principal) {
        if ("*".equals(principal)) {
            return "All";
        }
        if (AwsArnUtils.isArn(principal)) {
            String resource = AwsArnUtils.parse(principal).resource();
            if ("root".equals(resource)) {
                return "Account";
            }
            if (resource.startsWith("user/")) {
                return "User";
            }
            if (resource.startsWith("role/")) {
                return "Role";
            }
            if (resource.startsWith("ou/")) {
                return "OrganizationUnit";
            }
        }
        throw invalid("The principal " + principal + " is not valid.");
    }

    /** The name of an endpoint service of another AWS service's own, which no service configuration describes. */
    public static String newServiceName(String region) {
        return serviceName(region, newServiceId());
    }

    private static String newServiceId() {
        return SERVICE_ID_PREFIX + randomHex(17);
    }

    static String serviceName(String region, String serviceId) {
        String prefix = AwsRegionFacts.vpcEndpointServiceNamePrefix(AwsRegions.partitionFor(region))
                .orElse(DEFAULT_SERVICE_NAME_PREFIX);
        return prefix + "." + region + "." + serviceId;
    }

    static String baseEndpointDnsName(String region, String serviceId) {
        return serviceId + "." + region + ".vpce." + AwsRegions.dnsSuffixFor(region);
    }

    /** The zones of the service's load balancers that still exist. */
    List<String> availabilityZones(String region, VpcEndpointServiceConfiguration configuration) {
        List<String> arns = new ArrayList<>(configuration.networkLoadBalancerArns());
        arns.addAll(configuration.gatewayLoadBalancerArns());
        Set<String> zones = new TreeSet<>();
        for (LoadBalancer loadBalancer : loadBalancing.describeLoadBalancers(region, List.of(), List.of(), null, null)) {
            if (arns.contains(loadBalancer.getLoadBalancerArn()) && loadBalancer.getAvailabilityZones() != null) {
                loadBalancer.getAvailabilityZones().stream()
                        .map(AvailabilityZone::getZoneName)
                        .forEach(zones::add);
            }
        }
        return List.copyOf(zones);
    }

    private void requireLoadBalancers(String region, List<String> networkArns, List<String> gatewayArns) {
        requireOneKind(networkArns, gatewayArns);
        networkArns.forEach(arn -> requireLoadBalancer(region, arn, "network"));
        gatewayArns.forEach(arn -> requireLoadBalancer(region, arn, "gateway"));
    }

    private static void requireOneKind(List<String> networkArns, List<String> gatewayArns) {
        if (networkArns.isEmpty() && gatewayArns.isEmpty()) {
            throw invalid("A Network Load Balancer or a Gateway Load Balancer is required.");
        }
        if (!networkArns.isEmpty() && !gatewayArns.isEmpty()) {
            throw new AwsException("InvalidParameterCombination",
                    "Network Load Balancers and Gateway Load Balancers cannot be used together.", 400);
        }
    }

    private void requireLoadBalancer(String region, String arn, String type) {
        Optional<LoadBalancer> named = loadBalancing.describeLoadBalancers(region, List.of(), List.of(), null, null)
                .stream()
                .filter(loadBalancer -> arn.equals(loadBalancer.getLoadBalancerArn()))
                .findFirst();
        if ("network".equals(type) && named.filter(found -> "application".equals(found.getType())).isPresent()) {
            // AWS answers this one with no message.
            throw new AwsException("InvalidNetworkLoadBalancerArn.Malformed", "", 400);
        }
        if (named.filter(found -> type.equals(found.getType())).isEmpty()) {
            throw invalid("The " + type + " load balancer " + arn + " was not found.");
        }
    }

    private static void requireIpAddressTypes(List<String> ipAddressTypes) {
        if (!IP_ADDRESS_TYPES.containsAll(ipAddressTypes)) {
            throw new AwsException("InvalidParameterValue", "Supported IP address types are ipv4 and ipv6.", 400);
        }
    }

    private static List<String> apply(List<String> current, List<String> add, List<String> remove) {
        Set<String> values = new LinkedHashSet<>(current);
        values.addAll(add);
        remove.forEach(values::remove);
        return List.copyOf(values);
    }

    private static String verificationName(String privateDnsName) {
        return privateDnsName == null ? null : "_" + randomHex(20);
    }

    private static String verificationValue(String privateDnsName) {
        return privateDnsName == null ? null : "vpce:" + randomHex(20);
    }

    private List<VpcEndpointServiceConfiguration> all(String region) {
        String prefix = key(region, "");
        return configurations.scan(storeKey -> storeKey.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(VpcEndpointServiceConfiguration::serviceId))
                .toList();
    }

    private static AwsException notFound(String serviceId) {
        return new AwsException("InvalidVpcEndpointServiceId.NotFound",
                "The VpcEndpointService Id '" + serviceId + "' does not exist", 400);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameter", message, 400);
    }

    private static String key(String region, String serviceId) {
        return region + "::" + serviceId;
    }
}
