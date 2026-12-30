package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.iam.ServiceCaller;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Gen3NetworkConnectorsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/operator";
    private static final Map<String, String> VPCS = Map.of("subnet-aaaaaaaa", "vpc-1", "subnet-bbbbbbbb", "vpc-1",
            "subnet-cccccccc", "vpc-2", "sg-aaaaaaaa", "vpc-1", "sg-bbbbbbbb", "vpc-1", "sg-cccccccc", "vpc-2");

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final AmplifyGen3TestService services = AmplifyGen3TestService.create(ACCOUNT, REGION,
            mock(CloudWatchLogsService.class), new MutableClock(), 0);
    private final ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
    private final Gen3NetworkConnectors connectors = services.connectors(ec2, roles,
            new RegionResolver(REGION, ACCOUNT), new MutableClock());
    private final Set<String> interfaces = new HashSet<>();

    @BeforeEach
    void giveEc2ItsNetwork() {
        when(ec2.describeSubnets(eq(REGION), any(), any(Map.class))).thenAnswer(call ->
                known(call.getArgument(1)).stream().map(id -> {
                    Subnet subnet = new Subnet();
                    subnet.setSubnetId(id);
                    subnet.setVpcId(VPCS.get(id));
                    return subnet;
                }).toList());
        when(ec2.describeSecurityGroups(eq(REGION), any(), any(), any(Map.class))).thenAnswer(call ->
                known(call.getArgument(1)).stream().map(id -> {
                    SecurityGroup group = new SecurityGroup();
                    group.setGroupId(id);
                    group.setVpcId(VPCS.get(id));
                    return group;
                }).toList());
        when(ec2.createNetworkInterface(eq(REGION), anyString(), anyString(), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    NetworkInterface made = new NetworkInterface();
                    made.setNetworkInterfaceId("eni-" + call.getArgument(1) + "-" + interfaces.size());
                    interfaces.add(made.getNetworkInterfaceId());
                    return made;
                });
        doAnswer(call -> interfaces.remove(call.<String>getArgument(1)))
                .when(ec2).deleteNetworkInterface(eq(REGION), anyString());
    }

    private static List<String> known(List<String> ids) {
        return ids.stream().filter(VPCS::containsKey).toList();
    }

    @Test
    void connectorHasAnInterfaceInEachSubnetUntilItIsDeleted() {
        Gen3NetworkConnector created = create("\"subnet-aaaaaaaa\",\"subnet-bbbbbbbb\"", "\"sg-aaaaaaaa\"");
        assertEquals("arn:aws:amplifygen3:us-east-1:000000000000:network-connector/vpc", created.arn());
        assertNull(created.updatedAt());
        assertEquals(Set.copyOf(created.interfaceIds()), interfaces);
        assertEquals(2, interfaces.size());
        assertError("ConflictException", "Network connector 'vpc' already exists",
                () -> create("\"subnet-aaaaaaaa\"", "\"sg-aaaaaaaa\""));

        Gen3NetworkConnector changed = connectors.update("vpc", json("{\"SubnetIds\":[\"subnet-bbbbbbbb\"]}"), REGION);
        assertNotNull(changed.updatedAt());
        assertEquals(List.of("sg-aaaaaaaa"), changed.securityGroupIds());
        assertEquals(Set.copyOf(changed.interfaceIds()), interfaces);
        assertEquals(1, interfaces.size());

        connectors.restore(created);
        assertEquals(created.subnetIds(), connectors.get("vpc", REGION).subnetIds());
        assertEquals(2, interfaces.size());

        connectors.delete("vpc", REGION);
        assertTrue(interfaces.isEmpty());
        assertError("ResourceNotFoundException", "Network connector 'vpc' not found",
                () -> connectors.get("vpc", REGION));
    }

    @Test
    void everythingHasToBeInOneVpcThatStays() {
        assertInvalid(() -> create("\"subnet-aaaaaaaa\",\"subnet-cccccccc\"", "\"sg-aaaaaaaa\""));
        assertInvalid(() -> create("\"subnet-aaaaaaaa\"", "\"sg-cccccccc\""));
        assertInvalid(() -> create("\"subnet-dddddddd\"", "\"sg-aaaaaaaa\""));
        assertInvalid(() -> connectors.create(json(request("\"subnet-aaaaaaaa\"", "\"sg-aaaaaaaa\"",
                "arn:aws:iam::111111111111:role/operator")), REGION));
        create("\"subnet-aaaaaaaa\"", "\"sg-aaaaaaaa\"");
        assertInvalid(() -> connectors.update("vpc",
                json("{\"SubnetIds\":[\"subnet-cccccccc\"],\"SecurityGroupIds\":[\"sg-cccccccc\"]}"), REGION));
        assertEquals(1, interfaces.size());
    }

    @Test
    void attachedConnectorIsListedWithItsStagesAndStays() {
        String arn = create("\"subnet-aaaaaaaa\"", "\"sg-aaaaaaaa\"").arn();
        AmplifyGen3TestService.createShop(services.gen3(), REGION);
        String attach = "{\"NetworkConfig\":{\"BuildNetworkConnectorArn\":\"%1$s\","
                + "\"ComputeNetworkConnectorArn\":\"%1$s\"}}";
        assertInvalid(() -> services.gen3().updateEnvironment("shop", "preview", json(attach.formatted(arn + "x")),
                REGION));
        services.gen3().updateEnvironment("shop", "preview", json(attach.formatted(arn)), REGION);

        List<Gen3NetworkConnectors.Reference> found = connectors.environments("vpc", null, null, REGION).items();
        assertEquals(1, found.size());
        assertEquals("preview", found.getFirst().environment().name());
        assertEquals(List.of("BUILD", "COMPUTE"), found.getFirst().connectionTypes());
        assertEquals("ConflictException", refused(() -> connectors.delete("vpc", REGION)).getErrorCode());

        services.gen3().updateEnvironment("shop", "preview", json(attach.formatted("")), REGION);
        connectors.delete("vpc", REGION);
        assertTrue(connectors.list(null, null, null, REGION).items().isEmpty());
    }

    @Test
    void connectorFailsWhoseRoleAmplifyCannotUse() {
        when(roles.enforces()).thenReturn(true);
        ServiceCaller amplify = ServiceCaller.of("network-connectors.amplifygen3.amazonaws.com", null, null);
        String ec2Arn = "arn:aws:ec2:us-east-1:000000000000:";
        List<Permission> needed = List.of(
                new Permission("ec2:CreateNetworkInterface", ec2Arn + "subnet/subnet-aaaaaaaa"),
                new Permission("ec2:CreateNetworkInterface", ec2Arn + "security-group/sg-aaaaaaaa"),
                new Permission("ec2:DescribeSubnets", "*"), new Permission("ec2:DescribeSecurityGroups", "*"));
        when(roles.refusal(ROLE, ACCOUNT, amplify, List.of())).thenReturn(Optional.of("untrusted"));
        when(roles.refusal(ROLE, ACCOUNT, amplify, needed)).thenReturn(Optional.of("not allowed"));

        Gen3NetworkConnector failed = create("\"subnet-aaaaaaaa\"", "\"sg-aaaaaaaa\"");
        assertEquals("CREATE_FAILED", failed.status());
        assertEquals("The service is unable to assume the provided NetworkConnectorOperatorRole", failed.failure());
        assertTrue(interfaces.isEmpty());
        assertEquals(List.of(failed), connectors.list("CREATE_FAILED", null, null, REGION).items());
        assertTrue(connectors.list("ACTIVE", null, null, REGION).items().isEmpty());

        when(roles.refusal(ROLE, ACCOUNT, amplify, List.of())).thenReturn(Optional.empty());
        assertEquals("unauthorized operation while calling EC2 due to invalid ConnectorOperatorRole permissions",
                connectors.update("vpc", json("{}"), REGION).failure());

        when(roles.refusal(ROLE, ACCOUNT, amplify, needed)).thenReturn(Optional.empty());
        Gen3NetworkConnector active = connectors.update("vpc", json("{}"), REGION);
        assertEquals("ACTIVE", active.status());
        assertEquals(1, interfaces.size());

        when(roles.refusal(ROLE, ACCOUNT, amplify, List.of())).thenReturn(Optional.of("untrusted"));
        Gen3NetworkConnector kept = connectors.update("vpc", json("{\"SubnetIds\":[\"subnet-bbbbbbbb\"]}"), REGION);
        assertEquals("UPDATE_FAILED", kept.status());
        assertEquals(active.subnetIds(), kept.subnetIds());
        assertEquals(1, interfaces.size());
    }

    private Gen3NetworkConnector create(String subnets, String groups) {
        return connectors.create(json(request(subnets, groups, ROLE)), REGION);
    }

    private static String request(String subnets, String groups, String role) {
        return "{\"NetworkConnectorName\":\"vpc\",\"SubnetIds\":[" + subnets + "],\"SecurityGroupIds\":[" + groups
                + "],\"NetworkConnectorRoleArn\":\"" + role + "\"}";
    }

    private void assertInvalid(Runnable call) {
        assertEquals("ValidationException", refused(call).getErrorCode());
    }

    private void assertError(String code, String message, Runnable call) {
        AwsException refusal = refused(call);
        assertEquals(code, refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
    }

    /** What {@code call} is refused with, which must leave the connectors and their interfaces as they are. */
    private AwsException refused(Runnable call) {
        List<Object> before = List.of(services.connect().connectors(REGION), Set.copyOf(interfaces));
        AwsException refusal = assertThrows(AwsException.class, call::run);
        assertEquals(before, List.of(services.connect().connectors(REGION), Set.copyOf(interfaces)));
        return refusal;
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
