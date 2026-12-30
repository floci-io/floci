package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceCaller;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The network connectors of the account. Each has a network interface in every one of its subnets. The builds and the
 * servers of an environment run in Floci's own network, whatever connector it has.
 */
@ApplicationScoped
public class Gen3NetworkConnectors {

    private static final Logger LOG = Logger.getLogger(Gen3NetworkConnectors.class);
    private static final String INTERFACE_NOT_FOUND = "InvalidNetworkInterfaceID.NotFound";
    private static final Map<String, String> CONNECTION_TYPES = Map.of("BuildNetworkConnectorArn", "BUILD",
            "ComputeNetworkConnectorArn", "COMPUTE");

    private final AmplifyGen3Service gen3;
    private final Gen3ConnectStore store;
    private final Ec2Service ec2;
    private final ServiceRoleAuthorizer roles;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Inject
    public Gen3NetworkConnectors(AmplifyGen3Service gen3, Gen3ConnectStore store, Ec2Service ec2,
                                 ServiceRoleAuthorizer roles, RegionResolver regionResolver,
                                 ObjectMapper objectMapper, Clock clock) {
        this.gen3 = gen3;
        this.store = store;
        this.ec2 = ec2;
        this.roles = roles;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** An environment with a connector; {@code connectionTypes} is one or both of {@code BUILD} and {@code COMPUTE}. */
    public record Reference(Gen3App app, Gen3Environment environment, List<String> connectionTypes) {
    }

    public Gen3NetworkConnector create(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateNetworkConnector", request);
        String name = request.get("NetworkConnectorName").stringValue();
        String role = request.get("NetworkConnectorRoleArn").stringValue();
        checkRole(role);
        Map<String, String> tags = AmplifyGen3Service.tags(request);
        List<String> subnets = strings(request.get("SubnetIds"));
        List<String> groups = strings(request.get("SecurityGroupIds"));
        synchronized (gen3.lock()) {
            if (store.connector(region, name).isPresent()) {
                throw new AwsException("ConflictException", "Network connector '" + name + "' already exists", 409);
            }
            vpcOf(subnets, groups, region);
            String failure = refusal(role, subnets, groups, region).orElse(null);
            Gen3NetworkConnector connector = new Gen3NetworkConnector(region, name,
                    regionResolver.buildArn(AmplifyGen3Service.SERVICE, region, "network-connector/" + name), subnets,
                    groups, role, failure == null ? createInterfaces(name, subnets, groups, region) : List.of(),
                    now(), null, tags, failure);
            store.put(connector);
            return connector;
        }
    }

    public Gen3NetworkConnector get(String name, String region) {
        AmplifyGen3RequestShapes.check("GetNetworkConnector", named(name));
        return require(name, region);
    }

    public PaginatedResult<Gen3NetworkConnector> list(String status, Integer maxResults, String nextToken,
                                                      String region) {
        ObjectNode request = objectMapper.createObjectNode();
        if (status != null) {
            request.put("StatusFilter", status);
        }
        AmplifyGen3RequestShapes.check("ListNetworkConnectors",
                AmplifyGen3Service.paged(request, maxResults, nextToken));
        List<Gen3NetworkConnector> all = store.connectors(region).stream()
                .filter(connector -> status == null || status.equals(connector.status())).toList();
        return AmplifyGen3Service.page(all, Gen3NetworkConnector::name, maxResults, nextToken);
    }

    /** Changes the subnets, the security groups or the role. The VPC stays, as the User Guide has it. */
    public Gen3NetworkConnector update(String name, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("UpdateNetworkConnector",
                AmplifyGen3Service.with(request, "NetworkConnectorName", name));
        synchronized (gen3.lock()) {
            Gen3NetworkConnector before = require(name, region);
            String role = request.path("NetworkConnectorRoleArn").stringValue(before.roleArn());
            checkRole(role);
            List<String> subnets = request.hasNonNull("SubnetIds") ? strings(request.get("SubnetIds"))
                    : before.subnetIds();
            List<String> groups = request.hasNonNull("SecurityGroupIds") ? strings(request.get("SecurityGroupIds"))
                    : before.securityGroupIds();
            Optional<String> failure = refusal(role, subnets, groups, region);
            if (failure.isPresent()) {
                Gen3NetworkConnector failed = before.failed(failure.get(), now());
                store.put(failed);
                return failed;
            }
            if (Gen3NetworkConnector.ACTIVE.equals(before.status()) && subnets.equals(before.subnetIds())
                    && groups.equals(before.securityGroupIds())) {
                Gen3NetworkConnector changed = before.with(subnets, groups, role, before.interfaceIds(), now());
                store.put(changed);
                return changed;
            }
            String vpc = vpcOf(subnets, groups, region);
            Set<String> held = new HashSet<>();
            ec2.describeSubnets(region, before.subnetIds(), Map.of()).forEach(subnet -> held.add(subnet.getVpcId()));
            if (!held.isEmpty() && !held.contains(vpc)) {
                throw Gen3Settings.invalid("The VPC of network connector '" + name + "' cannot be changed.");
            }
            Gen3NetworkConnector changed = before.with(subnets, groups, role,
                    createInterfaces(name, subnets, groups, region), now());
            store.put(changed);
            deleteInterfaces(before.interfaceIds(), region);
            return changed;
        }
    }

    /** Puts a connector back as {@code before} has it, with new network interfaces if it changed those. */
    public void restore(Gen3NetworkConnector before) {
        synchronized (gen3.lock()) {
            Gen3NetworkConnector current = require(before.name(), before.region());
            if (current.interfaceIds().equals(before.interfaceIds())) {
                store.put(before);
                return;
            }
            List<String> interfaces = createInterfaces(before.name(), before.subnetIds(), before.securityGroupIds(),
                    before.region());
            store.put(new Gen3NetworkConnector(before.region(), before.name(), before.arn(), before.subnetIds(),
                    before.securityGroupIds(), before.roleArn(), interfaces, before.createdAt(), before.updatedAt(),
                    before.tags(), before.failure()));
            deleteInterfaces(current.interfaceIds(), before.region());
        }
    }

    public void delete(String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteNetworkConnector", named(name));
        synchronized (gen3.lock()) {
            Gen3NetworkConnector connector = require(name, region);
            if (!references(connector).isEmpty()) {
                throw new AwsException("ConflictException",
                        "Network connector '" + name + "' is attached to one or more environments", 409);
            }
            store.delete(connector);
            deleteInterfaces(connector.interfaceIds(), region);
        }
    }

    public PaginatedResult<Reference> environments(String name, Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("GetEnvironmentsForNetworkConnector",
                AmplifyGen3Service.paged(named(name), maxResults, nextToken));
        return AmplifyGen3Service.page(references(require(name, region)), found -> found.environment().arn(),
                maxResults, nextToken);
    }

    private List<Reference> references(Gen3NetworkConnector connector) {
        List<Reference> references = new ArrayList<>();
        for (Gen3App app : gen3.inRegion(connector.region())) {
            for (Gen3Environment environment : app.environments().values()) {
                List<String> types = environment.settings().path("NetworkConfig").properties().stream()
                        .filter(attached -> connector.arn().equals(attached.getValue().stringValue()))
                        .map(attached -> CONNECTION_TYPES.get(attached.getKey())).sorted().toList();
                if (!types.isEmpty()) {
                    references.add(new Reference(app, environment, types));
                }
            }
        }
        return references;
    }

    /** The one VPC all of them are in. */
    private String vpcOf(List<String> subnetIds, List<String> groupIds, String region) {
        List<Subnet> subnets;
        List<SecurityGroup> groups;
        try {
            subnets = ec2.describeSubnets(region, subnetIds, Map.of());
            groups = ec2.describeSecurityGroups(region, groupIds, List.of(), Map.of());
        } catch (AwsException e) {
            throw Gen3Settings.invalid(e.getMessage());
        }
        requireAll("subnet", subnetIds, subnets.stream().map(Subnet::getSubnetId).toList());
        requireAll("security group", groupIds, groups.stream().map(SecurityGroup::getGroupId).toList());
        Set<String> vpcs = new HashSet<>();
        subnets.forEach(subnet -> vpcs.add(subnet.getVpcId()));
        groups.forEach(group -> vpcs.add(group.getVpcId()));
        if (vpcs.size() != 1) {
            throw Gen3Settings.invalid("All subnets and security groups must be in the same VPC.");
        }
        return vpcs.iterator().next();
    }

    private static void requireAll(String kind, List<String> ids, List<String> found) {
        for (String id : ids) {
            if (!found.contains(id)) {
                throw Gen3Settings.invalid("The " + kind + " '" + id + "' does not exist.");
            }
        }
    }

    /**
     * Why Amplify cannot make the network interfaces as {@code role}, in the words of the Amplify User Guide ("Connect
     * to your VPC", troubleshooting), or empty when it can. Amplify assumes it for no resource or account: "Amplify
     * cannot assume a role that has" an {@code aws:SourceAccount} condition.
     */
    private Optional<String> refusal(String role, List<String> subnets, List<String> groups, String region) {
        if (!roles.enforces()) {
            return Optional.empty();
        }
        String account = regionResolver.getAccountId();
        List<String> resources = Stream.concat(
                subnets.stream().map(id -> regionResolver.buildArn("ec2", region, "subnet/" + id)),
                groups.stream().map(id -> regionResolver.buildArn("ec2", region, "security-group/" + id))).toList();
        ServiceCaller amplify = ServiceCaller.of(ServicePrincipals.of(IamAuthorizedActions.guideRoleTrusts(
                AmplifyGen3Service.SERVICE, "ec2", resources)), null, null);
        if (roles.refusal(role, account, amplify, List.of()).isPresent()) {
            return Optional.of("The service is unable to assume the provided NetworkConnectorOperatorRole");
        }
        return roles.refusal(role, account, amplify, IamAuthorizedActions.guideRolePermissions(
                AmplifyGen3Service.SERVICE, "ec2", resources)).map(refused ->
                "unauthorized operation while calling EC2 due to invalid ConnectorOperatorRole permissions");
    }

    private void checkRole(String role) {
        if (!AwsArnUtils.parse(role).accountId().equals(regionResolver.getAccountId())) {
            throw Gen3Settings.invalid("The role '" + role + "' is not in this account.");
        }
    }

    private List<String> createInterfaces(String name, List<String> subnets, List<String> groups, String region) {
        List<String> created = new ArrayList<>();
        try {
            for (String subnet : new HashSet<>(subnets)) {
                NetworkInterface made = ec2.createNetworkInterface(region, subnet,
                        "Amplify network connector: " + name, null, List.of(), groups, List.of());
                created.add(made.getNetworkInterfaceId());
                ec2.holdNetworkInterfaceForService(region, made.getNetworkInterfaceId());
            }
            return created;
        } catch (RuntimeException e) {
            deleteInterfaces(created, region);
            throw e instanceof AwsException refusal ? Gen3Settings.invalid(refusal.getMessage()) : e;
        }
    }

    private void deleteInterfaces(List<String> interfaceIds, String region) {
        for (String id : interfaceIds) {
            try {
                ec2.releaseNetworkInterfaceFromService(region, id);
                ec2.deleteNetworkInterface(region, id);
            } catch (AwsException e) {
                // The connector is changed or gone by now, so one that stays has to be deleted by hand.
                Logger.Level level = INTERFACE_NOT_FOUND.equals(e.getErrorCode()) ? Logger.Level.DEBUG
                        : Logger.Level.WARN;
                LOG.logv(level, "Network interface {0} of an Amplify network connector was not deleted: {1}", id,
                        e.getMessage());
            }
        }
    }

    private Gen3NetworkConnector require(String name, String region) {
        return store.connector(region, name).orElseThrow(() ->
                AmplifyGen3Service.notFound("Network connector '" + name + "' not found"));
    }

    private ObjectNode named(String name) {
        return objectMapper.createObjectNode().put("NetworkConnectorName", name);
    }

    private static List<String> strings(JsonNode list) {
        List<String> strings = new ArrayList<>();
        list.forEach(item -> strings.add(item.stringValue()));
        return strings;
    }

    private double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }
}
