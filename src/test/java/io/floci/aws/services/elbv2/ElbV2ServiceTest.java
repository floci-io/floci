package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.ElbV2CfnProvisioner;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.DrainingTarget;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.elbv2.model.TargetHealth;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.allowPublications;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ElbV2ServiceTest {

    private static final String REGION = "us-west-2";

    // Application Load Balancers require subnets in at least two Availability Zones.
    private static final List<String> ALB_SUBNETS = List.of("subnet-a", "subnet-b");

    private static final String HELD_CERTIFICATE =
            "arn:aws:iam::000000000000:server-certificate/held";
    private static final String OTHER_CERTIFICATE =
            "arn:aws:iam::000000000000:server-certificate/other";

    @Mock
    ElbV2DataPlane dataPlane;

    @Mock
    ElbV2HealthChecker healthChecker;

    @Mock
    Ec2Service ec2Service;

    private ElbV2Service service;

    @Test
    void intervalUpdateAndRollbackRescheduleMonitoring() {
        String arn = createTargetGroup("interval-update");
        TargetGroup group = service.describeTargetGroups(REGION, null, List.of(arn), null).getFirst();
        Integer original = group.getHealthCheckIntervalSeconds();
        clearInvocations(healthChecker);
        service.modifyTargetGroup(REGION, arn, null, null, null, null, 7, null, null, null, null);
        verify(healthChecker).startMonitoring(group);
        clearInvocations(healthChecker);
        service.modifyTargetGroup(REGION, arn, null, null, null, null, original, null, null, null, null);
        verify(healthChecker).startMonitoring(group);
        clearInvocations(healthChecker);
        service.modifyTargetGroup(REGION, arn, null, null, null, "/changed", null, null, null, null, null);
        verifyNoInteractions(healthChecker);
    }

    @Test
    void multiValueHeadersAttributeMustBeTrueOrFalse() {
        String arn = createTargetGroup("multi-value-flag");
        service.modifyTargetGroupAttributes(REGION, arn, Map.of("lambda.multi_value_headers.enabled", "true"));

        assertRefused("ValidationError",
                "The value of 'lambda.multi_value_headers.enabled' must be 'true' or 'false', but was 'yes'",
                () -> service.modifyTargetGroupAttributes(REGION, arn,
                        Map.of("lambda.multi_value_headers.enabled", "yes", "stickiness.enabled", "true")));

        Map<String, String> attributes = service.describeTargetGroupAttributes(REGION, arn);
        assertEquals("true", attributes.get("lambda.multi_value_headers.enabled"));
        assertEquals("false", attributes.get("stickiness.enabled"));
    }

    @Test
    void drainSettingsMustBeInRangeAndBooleans() {
        String arn = createTargetGroup("drain-settings");
        service.modifyTargetGroupAttributes(REGION, arn, Map.of(
                "deregistration_delay.timeout_seconds", "30",
                "deregistration_delay.connection_termination.enabled", "true"));
        String delay = "deregistration_delay.timeout_seconds";
        for (String bad : List.of("soon", "-5", "86400", "+30")) {
            assertRefused("ValidationError",
                    "The value of '" + delay + "' must be a whole number of seconds between 0 and 3600, but was '"
                            + bad + "'",
                    () -> service.modifyTargetGroupAttributes(REGION, arn,
                            Map.of(delay, bad, "stickiness.enabled", "true")));
        }
        assertRefused("ValidationError",
                "The value of 'deregistration_delay.connection_termination.enabled' must be 'true' or 'false', "
                        + "but was 'yes'",
                () -> service.modifyTargetGroupAttributes(REGION, arn,
                        Map.of("deregistration_delay.connection_termination.enabled", "yes")));

        Map<String, String> attributes = service.describeTargetGroupAttributes(REGION, arn);
        assertEquals("30", attributes.get(delay));
        assertEquals("true", attributes.get("deregistration_delay.connection_termination.enabled"));
        assertEquals("false", attributes.get("stickiness.enabled"));
    }

    @Test
    void restoringSavedTargetGroupAttributesAllowsValuesAnEarlierVersionStored() {
        String arn = createTargetGroup("restore-attributes");
        service.restoreTargetGroupAttributes(REGION, arn, Map.of(
                "deregistration_delay.timeout_seconds", "soon",
                "deregistration_delay.connection_termination.enabled", "yes"));

        Map<String, String> attributes = service.describeTargetGroupAttributes(REGION, arn);
        assertEquals("soon", attributes.get("deregistration_delay.timeout_seconds"));
        assertEquals("yes", attributes.get("deregistration_delay.connection_termination.enabled"));
    }

    @Test
    void targetGroupAttributeUpdateLeavesTheMapAReaderHoldsUntouched() {
        String arn = createTargetGroup("attribute-snapshot");
        TargetGroup group = service.getTargetGroup(REGION, arn);
        Map<String, String> held = group.getAttributes();
        Map<String, String> before = Map.copyOf(held);

        service.modifyTargetGroupAttributes(REGION, arn, Map.of("stickiness.enabled", "true"));

        assertEquals(before, held);
        assertEquals("true", group.getAttributes().get("stickiness.enabled"));
    }

    @BeforeEach
    void setUp() {
        service = new ElbV2Service();
        allowPublications(dataPlane);
        service.dataPlane = dataPlane;
        service.healthChecker = healthChecker;
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.ec2Service = ec2Service;
        stubAlbSubnets(ec2Service);
    }

    @Test
    void rollbackRestoresLegacyDuplicateZoneSubnetsWhileNewRequestsRemainStrict() {
        LoadBalancer lb = service.createLoadBalancer(REGION, "legacy-subnets", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of());
        List<String> legacy = List.of("subnet-a", "subnet-b", "subnet-c");
        when(ec2Service.describeSubnets(REGION, legacy, Map.of())).thenReturn(List.of(
                subnet("subnet-a", REGION + "a"), subnet("subnet-b", REGION + "b"),
                subnet("subnet-c", REGION + "a")));
        assertThrows(AwsException.class, () -> service.setSubnetsFromRequest(REGION,
                lb.getLoadBalancerArn(), legacy));
        StackResource resource = subnetRollbackResource(lb, legacy);

        assertTrue(new ElbV2CfnProvisioner(service).rollbackUpdate(resource));

        assertEquals(legacy, lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
        assertFalse(resource.getAttributes().containsKey(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR));
        assertThrows(AwsException.class, () -> service.setSubnetsFromRequest(REGION,
                lb.getLoadBalancerArn(), legacy));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollbackRetainsSnapshotAndStateWhenPriorSubnetsAreMissingOrInAnotherVpc(boolean foreignVpc) {
        LoadBalancer lb = service.createLoadBalancer(REGION, "rollback-invalid-subnets", "internal", "application",
                "ipv4", ALB_SUBNETS, List.of(), Map.of());
        List<String> prior = List.of("subnet-a", "subnet-b", "subnet-c");
        Subnet other = subnet("subnet-c", REGION + "a");
        other.setVpcId("vpc-other");
        when(ec2Service.describeSubnets(REGION, prior, Map.of())).thenReturn(foreignVpc
                ? List.of(subnet("subnet-a", REGION + "a"), subnet("subnet-b", REGION + "b"), other)
                : List.of(subnet("subnet-a", REGION + "a"), subnet("subnet-b", REGION + "b")));
        StackResource resource = subnetRollbackResource(lb, prior);

        AwsException failure = assertThrows(AwsException.class,
                () -> new ElbV2CfnProvisioner(service).rollbackUpdate(resource));

        assertEquals(foreignVpc ? "InvalidConfigurationRequest" : "SubnetNotFound", failure.getErrorCode());
        assertEquals(ALB_SUBNETS, lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
        assertEquals(String.join(",", prior), resource.getAttributes()
                .get(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR));
        assertEquals("vpc-a", lb.getVpcId());
    }

    private static StackResource subnetRollbackResource(LoadBalancer lb, List<String> subnets) {
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::ElasticLoadBalancingV2::LoadBalancer");
        resource.setPhysicalId(lb.getLoadBalancerArn());
        resource.getAttributes().put(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR,
                String.join(",", subnets));
        return resource;
    }

    @ParameterizedTest
    @CsvSource({
        "ap-northeast-3,AWS,none,false",
        "us-east-1,AWS,none,false",
        "us-east-1,ALLOW_SINGLE_ZONE,none,true",
        "us-east-1,AWS,ALLOW_SINGLE_ZONE,true",
        "ap-northeast-3,ALLOW_SINGLE_ZONE,AWS,false",
        "us-east-1,ALLOW_SINGLE_ZONE,AWS,false"
    })
    void albZonePolicyAppliesToCreateAndSetSubnets(String region, EmulatorConfig.AlbZoneRule global,
                                                  String regional, boolean allowed) {
        Map<String, EmulatorConfig.AlbZoneRule> overrides = "none".equals(regional) ? Map.of()
                : Map.of(region, EmulatorConfig.AlbZoneRule.valueOf(regional));
        service.config = albZoneConfig(global, overrides);
        service.regionResolver = new RegionResolver(region, "000000000000");
        lenient().when(ec2Service.describeSubnets(eq(region), anyList(), eq(Map.of())))
                .thenAnswer(invocation -> invocation.<List<String>>getArgument(1).stream()
                        .map(id -> subnet(id, region + ("subnet-a".equals(id) ? "a" : "b"))).toList());
        lenient().when(ec2Service.requireSubnet(eq(region), anyString()))
                .thenAnswer(invocation -> subnet(invocation.getArgument(1), region + "a"));
        LoadBalancer twoZones = service.createLoadBalancer(region, "two-zones", "internal", "application",
                "ipv4", ALB_SUBNETS, List.of(), Map.of());
        if (allowed) {
            LoadBalancer single = service.createLoadBalancer(region, "one-zone", "internal", "application",
                    "ipv4", List.of("subnet-a"), List.of(), Map.of());
            assertEquals(1, single.getAvailabilityZones().size());
            service.setSubnetsFromRequest(region, twoZones.getLoadBalancerArn(), List.of("subnet-a"));
            assertEquals(1, twoZones.getAvailabilityZones().size());
        } else {
            assertThrows(AwsException.class, () -> service.createLoadBalancer(region, "one-zone", "internal",
                    "application", "ipv4", List.of("subnet-a"), List.of(), Map.of()));
            assertThrows(AwsException.class, () -> service.setSubnetsFromRequest(region,
                    twoZones.getLoadBalancerArn(), List.of("subnet-a")));
            assertEquals(2, twoZones.getAvailabilityZones().size());
        }
        assertThrows(AwsException.class, () -> service.createLoadBalancer(region, "no-zone", "internal",
                "application", "ipv4", List.of(), List.of(), Map.of()));
        assertThrows(AwsException.class, () -> service.setSubnetsFromRequest(region,
                twoZones.getLoadBalancerArn(), List.of()));
    }

    @Test
    void singleZonePolicyStillRejectsMultipleSubnetsInTheSameZone() {
        String region = "ap-northeast-3";
        service.config = albZoneConfig(EmulatorConfig.AlbZoneRule.ALLOW_SINGLE_ZONE, Map.of());
        Subnet first = subnet("subnet-a", region + "a");
        Subnet second = subnet("subnet-b", region + "a");
        when(ec2Service.describeSubnets(region, ALB_SUBNETS, Map.of())).thenReturn(List.of(first, second));
        when(ec2Service.describeSubnets(region, List.of("subnet-a"), Map.of())).thenReturn(List.of(first));
        AwsException rejected = assertThrows(AwsException.class, () -> service.createLoadBalancer(region,
                "same-zone", "internal", "application", "ipv4", ALB_SUBNETS, List.of(), Map.of()));
        assertEquals("InvalidConfigurationRequest", rejected.getErrorCode());
        assertEquals("A load balancer cannot be attached to multiple subnets in the same Availability Zone",
                rejected.getMessage());
        LoadBalancer single = service.createLoadBalancer(region, "single-zone", "internal", "application",
                "ipv4", List.of("subnet-a"), List.of(), Map.of());
        assertThrows(AwsException.class,
                () -> service.setSubnetsFromRequest(region, single.getLoadBalancerArn(), ALB_SUBNETS));
        assertEquals(List.of("subnet-a"), single.getAvailabilityZones().stream()
                .map(AvailabilityZone::getSubnetId).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enablingAccessLogsChecksTheBucketOnlyWhileTheyAreDelivered(boolean delivered) {
        ElbV2AccessLogs accessLogs = mock(ElbV2AccessLogs.class);
        service.accessLogs = accessLogs;
        service.config = albZoneConfig(EmulatorConfig.AlbZoneRule.ALLOW_SINGLE_ZONE, Map.of());
        when(service.config.services().elbv2().accessLogsEnabled()).thenReturn(delivered);
        LoadBalancer lb = service.createLoadBalancer(REGION, "access-logs-delivery", "internal", "application",
                "ipv4", ALB_SUBNETS, List.of(), Map.of());

        service.modifyLoadBalancerAttributes(REGION, lb.getLoadBalancerArn(),
                Map.of("access_logs.s3.enabled", "true", "access_logs.s3.bucket", "no-such-bucket"));

        verify(accessLogs, times(delivered ? 1 : 0)).requireDeliverable(any());
        assertEquals("true", lb.getAttributes().get("access_logs.s3.enabled"));
    }

    private static EmulatorConfig albZoneConfig(EmulatorConfig.AlbZoneRule global,
                                                Map<String, EmulatorConfig.AlbZoneRule> overrides) {
        EmulatorConfig settings = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElbV2ServiceConfig elbv2 = mock(EmulatorConfig.ElbV2ServiceConfig.class);
        when(settings.services()).thenReturn(services);
        when(services.elbv2()).thenReturn(elbv2);
        when(elbv2.albZoneRule()).thenReturn(global);
        when(elbv2.albZoneRuleByRegion()).thenReturn(overrides);
        lenient().when(settings.hostname()).thenReturn(Optional.empty());
        return settings;
    }

    @Test
    void describeListenersRequiresEveryExplicitArn() {
        String lb = service.createLoadBalancer(REGION, "listener-lookup", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        String removed = service.createListener(REGION, lb, "HTTP", 8080, null,
                List.of(), List.of(), List.of(), Map.of()).getListenerArn();
        Listener retained = service.createListener(REGION, lb, "HTTP", 8081, null,
                List.of(), List.of(), List.of(), Map.of());
        service.deleteListener(REGION, removed);

        for (List<String> requested : List.of(List.of(removed),
                List.of(retained.getListenerArn(), removed), List.of(removed, retained.getListenerArn()))) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.describeListeners(REGION, null, requested));
            assertEquals("ListenerNotFound", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
        }
        AwsException otherRegion = assertThrows(AwsException.class,
                () -> service.describeListeners("us-east-1", null, List.of(retained.getListenerArn())));
        assertEquals("ListenerNotFound", otherRegion.getErrorCode());
        assertEquals(List.of(retained), service.describeListeners(REGION, lb, List.of()));
        assertEquals(List.of(retained),
                service.describeListeners(REGION, null, List.of(retained.getListenerArn())));
    }

    @Test
    void describeListenersRejectsADeletedBalancerAndItsListeners() {
        String lb = service.createLoadBalancer(REGION, "deleted-listeners", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        assertTrue(service.describeListeners(REGION, lb, List.of()).isEmpty());
        String listener = service.createListener(REGION, lb, "HTTP", 8080, null,
                List.of(), List.of(), List.of(), Map.of()).getListenerArn();
        service.deleteLoadBalancer(REGION, lb);

        AwsException missingListener = assertThrows(AwsException.class,
                () -> service.describeListeners(REGION, null, List.of(listener)));
        assertEquals("ListenerNotFound", missingListener.getErrorCode());
        assertEquals(400, missingListener.getHttpStatus());
        AwsException missingBalancer = assertThrows(AwsException.class,
                () -> service.describeListeners(REGION, lb, List.of()));
        assertEquals("LoadBalancerNotFound", missingBalancer.getErrorCode());
        assertEquals(400, missingBalancer.getHttpStatus());
        assertTrue(service.describeListeners(REGION, null, List.of()).isEmpty());
    }

    /**
     * Every type takes Subnets or SubnetMappings, so a balancer with neither is refused before a
     * subnet is looked up or anything is stored. The messages are the ones AWS gives an Application
     * or a Network Load Balancer; a Gateway Load Balancer gets the Network one.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NONE", value = {
        "NONE|At least two subnets in two different Availability Zones must be specified",
        "application|At least two subnets in two different Availability Zones must be specified",
        "network|At least one subnet must be specified",
        "gateway|At least one subnet must be specified"
    })
    void createLoadBalancerWithoutSubnetsIsRefused(String type, String message) {
        for (List<String> subnets : Arrays.<List<String>>asList(null, List.of())) {
            AwsException refusal = assertThrows(AwsException.class, () -> service.createLoadBalancer(REGION,
                    "no-subnets", null, type, null, subnets, List.of(), Map.of()));
            assertEquals("ValidationError", refusal.getErrorCode());
            assertEquals(message, refusal.getMessage());
            assertEquals(400, refusal.getHttpStatus());
        }
        assertTrue(service.describeLoadBalancers(REGION, null, null, null, null).isEmpty());
        verify(ec2Service, never()).describeSubnets(anyString(), anyList(), any());
    }

    /**
     * An Application Load Balancer takes subnets in at least two Availability Zones, so one subnet gets
     * the refusal a balancer with none gets. AWS counts before it looks the subnet up, so the subnet is
     * not looked up here either, and nothing is stored.
     */
    @ParameterizedTest
    @CsvSource(nullValues = "NONE", value = {"NONE", "application"})
    void anApplicationLoadBalancerOnOneSubnetIsRefusedBeforeTheSubnetIsLookedUp(String type) {
        // Stubbed so that a lookup before the count would reach the zone check, not a SubnetNotFound from the mock.
        lenient().when(ec2Service.describeSubnets(REGION, List.of("subnet-a"), Map.of()))
                .thenReturn(List.of(subnet("subnet-a", REGION + "a")));
        AwsException refusal = assertThrows(AwsException.class, () -> service.createLoadBalancer(REGION,
                "one-subnet", null, type, null, List.of("subnet-a"), List.of(), Map.of()));
        assertEquals("ValidationError", refusal.getErrorCode());
        assertEquals("At least two subnets in two different Availability Zones must be specified",
                refusal.getMessage());
        assertEquals(400, refusal.getHttpStatus());
        assertTrue(service.describeLoadBalancers(REGION, null, null, null, null).isEmpty());
        verify(ec2Service, never()).describeSubnets(anyString(), anyList(), any());
    }

    /**
     * A {@code Type} outside the model's enum is refused, as AWS refuses it, before anything is looked up or
     * stored, rather than read as an Application Load Balancer.
     */
    @ParameterizedTest
    @ValueSource(strings = {"other", "Application", ""})
    void aLoadBalancerOfATypeOutsideTheEnumIsRefused(String type) {
        AwsException refusal = assertThrows(AwsException.class, () -> service.createLoadBalancer(REGION,
                "unknown-type", null, type, null, List.of("subnet-a", "subnet-b"), List.of(), Map.of()));
        assertEquals("ValidationError", refusal.getErrorCode());
        assertEquals("1 validation error detected: Value '" + type + "' at 'type' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [application, network, gateway]", refusal.getMessage());
        assertEquals(400, refusal.getHttpStatus());
        assertTrue(service.describeLoadBalancers(REGION, null, null, null, null).isEmpty());
        verify(ec2Service, never()).describeSubnets(anyString(), anyList(), any());
    }

    /** A Network or Gateway Load Balancer can be in a single Availability Zone. */
    @ParameterizedTest
    @ValueSource(strings = {"network", "gateway"})
    void aNetworkOrGatewayLoadBalancerCanBeOnOneSubnet(String type) {
        when(ec2Service.describeSubnets(REGION, List.of("subnet-a"), Map.of()))
                .thenReturn(List.of(subnet("subnet-a", REGION + "a")));
        LoadBalancer created = service.createLoadBalancer(REGION, "one-subnet", null, type, null,
                List.of("subnet-a"), List.of(), Map.of());
        assertEquals("vpc-a", created.getVpcId());
        assertEquals(List.of("subnet-a"),
                created.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
    }

    /**
     * The API handler and the CloudFormation provisioner both take a request's subnets from here: one
     * side as given, an empty list for neither, and a refusal for both.
     */
    @Test
    void requestedSubnetsAreTheSubnetsOrTheMappingsNotBoth() {
        assertEquals(List.of("subnet-a"), ElbV2Service.requestedSubnets(List.of("subnet-a"), List.of()));
        assertEquals(List.of("subnet-b"), ElbV2Service.requestedSubnets(List.of(), List.of("subnet-b")));
        assertEquals(List.of(), ElbV2Service.requestedSubnets(List.of(), List.of()));
        AwsException both = assertThrows(AwsException.class,
                () -> ElbV2Service.requestedSubnets(List.of("subnet-a"), List.of("subnet-b")));
        assertEquals("ValidationError", both.getErrorCode());
        assertEquals("You can specify either subnets or subnet mappings, not both", both.getMessage());
        assertEquals(400, both.getHttpStatus());
    }

    /**
     * SetSubnets with neither Subnets nor SubnetMappings, left out or sent as empty lists, is refused
     * before any subnet is looked up, and the balancer keeps its zones and its VPC. A Network Load
     * Balancer gets the message AWS gives it; an Application Load Balancer gets the one
     * CreateLoadBalancer gives it, and a Gateway Load Balancer the Network one.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "application|At least two subnets in two different Availability Zones must be specified",
        "network|At least one subnet must be specified",
        "gateway|At least one subnet must be specified"
    })
    void setSubnetsWithNeitherSubnetsNorSubnetMappingsIsRefused(String type, String message) {
        LoadBalancer lb = service.createLoadBalancer(REGION, "set-none-" + type, "internal", type, "ipv4",
                ALB_SUBNETS, List.of(), Map.of());
        ElbV2QueryHandler handler = new ElbV2QueryHandler(service);
        clearInvocations(ec2Service);
        for (boolean emptyLists : new boolean[] {false, true}) {
            MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
            params.add("LoadBalancerArn", lb.getLoadBalancerArn());
            if (emptyLists) {
                params.add("Subnets", "");
                params.add("SubnetMappings", "");
            }
            Response response = handler.handle("SetSubnets", params, REGION);
            String xml = (String) response.getEntity();
            assertEquals(400, response.getStatus(), xml);
            assertTrue(xml.contains("<Code>ValidationError</Code>"), xml);
            assertTrue(xml.contains("<Message>" + message + "</Message>"), xml);
        }
        LoadBalancer kept = service.describeLoadBalancers(REGION, List.of(lb.getLoadBalancerArn()), null, null,
                null).getFirst();
        assertEquals(ALB_SUBNETS, kept.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
        assertEquals("vpc-a", kept.getVpcId());
        verify(ec2Service, never()).describeSubnets(anyString(), anyList(), any());
    }

    /**
     * Through the SetSubnets action with neither form: the message depends on the balancer's type, so a
     * balancer that does not exist is reported first.
     */
    @Test
    void setSubnetsForAMissingBalancerReportsItBeforeMissingSubnets() {
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("LoadBalancerArn",
                "arn:aws:elasticloadbalancing:" + REGION + ":000000000000:loadbalancer/net/missing/0123456789abcdef");

        Response response = new ElbV2QueryHandler(service).handle("SetSubnets", params, REGION);

        String xml = (String) response.getEntity();
        assertEquals(400, response.getStatus(), xml);
        assertTrue(xml.contains("<Code>LoadBalancerNotFound</Code>"), xml);
    }

    /**
     * A taken name is reported before missing subnets: a CloudFormation stack update finds the
     * balancer it keeps through DuplicateLoadBalancerName, whatever subnets its template names.
     */
    @Test
    void aTakenNameIsReportedBeforeMissingSubnets() {
        service.createLoadBalancer(REGION, "taken", "internal", "application", "ipv4", ALB_SUBNETS, List.of(),
                Map.of());
        AwsException refusal = assertThrows(AwsException.class, () -> service.createLoadBalancer(REGION,
                "taken", "internal", "application", "ipv4", List.of(), List.of(), Map.of()));
        assertEquals("DuplicateLoadBalancerName", refusal.getErrorCode());
    }

    @Test
    void aRequestRepeatingTheSameSettingsGetsTheExistingLoadBalancer() {
        LoadBalancer first = service.createLoadBalancerRequest(REGION, "replayed", "internal", "application",
                "ipv4", ALB_SUBNETS, List.of("sg-1"), Map.of("env", "dev"));
        LoadBalancer again = service.createLoadBalancerRequest(REGION, "replayed", "internal", null, null,
                ALB_SUBNETS.reversed(), List.of("sg-1"), Map.of("env", "dev"));
        assertEquals(first.getLoadBalancerArn(), again.getLoadBalancerArn());
        assertEquals(1, service.describeLoadBalancers(REGION, null, List.of("replayed"), null, null).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"scheme", "type", "ipAddressType", "subnets", "securityGroups", "tags"})
    void aRequestChangingASettingOfAnExistingNameIsRefused(String changed) {
        service.createLoadBalancerRequest(REGION, "replayed", "internal", "application", "ipv4", ALB_SUBNETS,
                List.of("sg-1"), Map.of("env", "dev"));
        AwsException refusal = assertThrows(AwsException.class, () -> service.createLoadBalancerRequest(REGION,
                "replayed",
                "scheme".equals(changed) ? "internet-facing" : "internal",
                "type".equals(changed) ? "network" : "application",
                "ipAddressType".equals(changed) ? "dualstack" : "ipv4",
                "subnets".equals(changed) ? List.of("subnet-a") : ALB_SUBNETS,
                "securityGroups".equals(changed) ? List.of("sg-2") : List.of("sg-1"),
                "tags".equals(changed) ? Map.of() : Map.of("env", "dev")));
        assertEquals("DuplicateLoadBalancerName", refusal.getErrorCode());
        assertEquals("A load balancer with the same name 'replayed' exists, but with different settings",
                refusal.getMessage());
        assertEquals(400, refusal.getHttpStatus());
    }

    @Test
    void aRequestRepeatingASubnetOfAnExistingNameIsRefused() {
        service.createLoadBalancerRequest(REGION, "replayed", "internal", "application", "ipv4", ALB_SUBNETS,
                List.of(), Map.of());
        AwsException refusal = assertThrows(AwsException.class, () -> service.createLoadBalancerRequest(REGION,
                "replayed", "internal", "application", "ipv4", List.of("subnet-a", "subnet-b", "subnet-a"),
                List.of(), Map.of()));
        assertEquals("DuplicateLoadBalancerName", refusal.getErrorCode());
    }

    @Test
    void anInternalCreateStillReportsATakenName() {
        service.createLoadBalancer(REGION, "taken", "internal", "application", "ipv4", ALB_SUBNETS, List.of(),
                Map.of());
        AwsException refusal = assertThrows(AwsException.class, () -> service.createLoadBalancer(REGION,
                "taken", "internal", "application", "ipv4", ALB_SUBNETS, List.of(), Map.of()));
        assertEquals("DuplicateLoadBalancerName", refusal.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "HTTPS", "TCP"})
    void createTargetGroupRejectsMissingPortBeforePublishing(String protocol) {
        AwsException error = assertThrows(AwsException.class, () -> service.createTargetGroup(
                REGION, "missing-port", protocol, null, null, "vpc-test", "ip",
                null, null, null, null, null, null, null, null, null, null, Map.of()));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("A port must be specified", error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeTargetGroups(REGION, null, List.of(), List.of()).isEmpty());
        verifyNoInteractions(dataPlane, healthChecker);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 65536, Integer.MAX_VALUE})
    void createListenerRejectsInvalidPortWithoutPublishing(int port) {
        String lb = service.createLoadBalancer(REGION, "listener-range", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        clearInvocations(dataPlane);
        AwsException error = assertThrows(AwsException.class, () -> service.createListener(REGION, lb,
                "HTTP", port, null, List.of(), List.of(), List.of(), Map.of()));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeListeners(REGION, lb, List.of()).isEmpty());
        assertTrue(service.describeRules(REGION, null, List.of()).isEmpty());
        verifyNoInteractions(dataPlane);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 65536, Integer.MAX_VALUE})
    void modifyListenerRejectsInvalidPortWithoutMutation(int port) {
        String lb = service.createLoadBalancer(REGION, "listener-change", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        Listener listener = service.createListener(REGION, lb, "HTTP", 8080, null,
                List.of(), List.of(), List.of(), Map.of());
        clearInvocations(dataPlane);
        AwsException error = assertThrows(AwsException.class, () -> service.modifyListener(REGION,
                listener.getListenerArn(), "HTTPS", port, "changed", List.of(HELD_CERTIFICATE), null, null));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(8080, listener.getPort());
        assertEquals("HTTP", listener.getProtocol());
        assertNull(listener.getSslPolicy());
        assertTrue(listener.servedCertificates().isEmpty());
        verifyNoInteractions(dataPlane);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 65535})
    void listenerPortBoundariesAndOmittedUpdateAreAccepted(int port) {
        String lb = service.createLoadBalancer(REGION, "listener-boundary", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        Listener listener = service.createListener(REGION, lb, "HTTP", port, null,
                List.of(), List.of(), List.of(), Map.of());
        assertEquals(port, listener.getPort());
        int replacement = port == 1 ? 65535 : 1;
        service.modifyListener(REGION, listener.getListenerArn(), null, replacement, null, null, null, null);
        assertEquals(replacement, listener.getPort());
        service.modifyListener(REGION, listener.getListenerArn(), null, null, null, null, null, null);
        assertEquals(replacement, listener.getPort());
    }

    @ParameterizedTest
    @NullAndEmptySource
    void httpsCreateNeedsADefaultBeforeAllocatingAListener(List<String> certificates) {
        String lb = service.createLoadBalancer(REGION, "https-default", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        AwsException refusal = assertThrows(AwsException.class, () -> service.createListener(REGION, lb,
                "HTTPS", 9443, null, certificates, List.of(), List.of(), Map.of("scope", "refused")));
        assertEquals("InvalidConfigurationRequest", refusal.getErrorCode());
        assertTrue(service.describeListeners(REGION, lb, List.of()).isEmpty());
        assertTrue(service.describeRules(REGION, null, List.of()).isEmpty());
        Listener retry = service.createListener(REGION, lb, "HTTPS", 9443, null,
                List.of(HELD_CERTIFICATE), List.of(), List.of(), Map.of());
        assertEquals(List.of(HELD_CERTIFICATE), retry.servedCertificates());
    }

    @ParameterizedTest
    @NullAndEmptySource
    void httpsModifyNeedsAnEffectiveDefaultBeforeChangingTheListener(List<String> certificates) {
        String lb = service.createLoadBalancer(REGION, "https-change", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        Listener listener = service.createListener(REGION, lb, "HTTP", 9080, null, List.of(), List.of(), List.of(), Map.of());
        AwsException refusal = assertThrows(AwsException.class, () -> service.modifyListener(REGION,
                listener.getListenerArn(), "HTTPS", 9443, "ELBSecurityPolicy-2016-08", certificates, null, null));
        assertEquals("InvalidConfigurationRequest", refusal.getErrorCode());
        assertEquals("HTTP", listener.getProtocol());
        assertEquals(9080, listener.getPort());
        assertEquals(List.of(), listener.servedCertificates());
        service.modifyListener(REGION, listener.getListenerArn(), "HTTPS", 9443, "ELBSecurityPolicy-2016-08",
                List.of(HELD_CERTIFICATE), null, null);
        assertEquals("HTTPS", listener.getProtocol());
        assertEquals(List.of(HELD_CERTIFICATE), listener.servedCertificates());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTPS", "TLS"})
    void defaultCertificateRemovalIsRefusedBeforeChangingTheList(String protocol) {
        String lbArn = service.createLoadBalancer(REGION, "default-cert-lb", "internal",
                "TLS".equals(protocol) ? "network" : "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String first = "arn:aws:iam::000000000000:server-certificate/first";
        String additional = "arn:aws:iam::000000000000:server-certificate/additional";
        String listenerArn = service.createListener(REGION, lbArn, protocol, 9443, null,
                List.of(first), List.of(), List.of(), Map.of()).getListenerArn();
        service.addListenerCertificates(REGION, listenerArn, List.of(additional));
        clearInvocations(dataPlane);

        AwsException rejected = assertThrows(AwsException.class,
                () -> service.removeListenerCertificates(REGION, listenerArn, List.of(additional, first)));
        assertEquals("OperationNotPermitted", rejected.getErrorCode());
        assertEquals(List.of(first, additional), describedCertificates(listenerArn));
        verifyNoInteractions(dataPlane);

        service.removeListenerCertificates(REGION, listenerArn, List.of(additional));
        assertEquals(List.of(first), describedCertificates(listenerArn));
        assertThrows(AwsException.class,
                () -> service.removeListenerCertificates(REGION, listenerArn, List.of(first)));
        assertEquals(List.of(first), describedCertificates(listenerArn));
    }

    @ParameterizedTest
    @NullAndEmptySource
    void missingHttpsDefaultIsRefusedEvenWithoutACertificateResolver(List<String> certificates) {
        String lbArn = service.createLoadBalancer(REGION, "missing-create", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        clearInvocations(dataPlane);
        AwsException rejected = assertThrows(AwsException.class, () -> service.createListener(
                REGION, lbArn, "HTTPS", 9443, null, certificates, List.of(), List.of(), Map.of()));
        assertEquals("InvalidConfigurationRequest", rejected.getErrorCode());
        assertTrue(service.describeListeners(REGION, lbArn, List.of()).isEmpty());
        assertTrue(service.describeRules(REGION, null, List.of()).isEmpty());
        verifyNoInteractions(dataPlane);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void missingEffectiveDefaultCannotChangeAnHttpListener(List<String> certificates) {
        String lbArn = service.createLoadBalancer(REGION, "missing-modify", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        Listener listener = service.createListener(REGION, lbArn, "HTTP", 8080, null,
                List.of(), List.of(), List.of(), Map.of());
        clearInvocations(dataPlane);
        AwsException rejected = assertThrows(AwsException.class, () -> service.modifyListener(
                REGION, listener.getListenerArn(), "HTTPS", 9443, "unchanged", certificates, null, null));
        assertEquals("InvalidConfigurationRequest", rejected.getErrorCode());
        assertEquals("HTTP", listener.getProtocol());
        assertEquals(8080, listener.getPort());
        assertTrue(listener.servedCertificates().isEmpty());
        verifyNoInteractions(dataPlane);
    }

    @Test
    void removalCannotDeleteADefaultPublishedByConcurrentModification() throws Exception {
        String lbArn = service.createLoadBalancer(REGION, "default-replacement-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String first = "arn:aws:iam::000000000000:server-certificate/first";
        String additional = "arn:aws:iam::000000000000:server-certificate/additional";
        String listener = service.createListener(REGION, lbArn, "HTTPS", 9443, null,
                List.of(first), List.of(), List.of(), Map.of()).getListenerArn();
        service.addListenerCertificates(REGION, listener, List.of(additional));
        CountDownLatch checkedOriginalDefault = new CountDownLatch(1);
        CountDownLatch releaseRemoval = new CountDownLatch(1);
        List<String> requested = new ArrayList<>(List.of(additional)) {
            @Override
            public boolean contains(Object value) {
                boolean contains = super.contains(value);
                checkedOriginalDefault.countDown();
                try {
                    assertTrue(releaseRemoval.await(5, TimeUnit.SECONDS), "removal was not released");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("removal interrupted", failure);
                }
                return contains;
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> removal = worker.submit(() -> service.removeListenerCertificates(REGION, listener, requested));
            assertTrue(checkedOriginalDefault.await(5, TimeUnit.SECONDS), "removal did not check the original default");
            service.modifyListener(REGION, listener, null, null, null, List.of(additional), null, null);
            assertEquals(List.of(additional, additional), describedCertificates(listener));
            releaseRemoval.countDown();
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> removal.get(5, TimeUnit.SECONDS));
            assertEquals("OperationNotPermitted", ((AwsException) refused.getCause()).getErrorCode());
            assertEquals(List.of(additional, additional), describedCertificates(listener));
            AwsException rejected = assertThrows(AwsException.class,
                    () -> service.removeListenerCertificates(REGION, listener, List.of(additional)));
            assertEquals("OperationNotPermitted", rejected.getErrorCode());
            assertEquals(List.of(additional, additional), describedCertificates(listener));
        } finally {
            releaseRemoval.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void parallelAddsCannotPassTheCeilingTheListenersShare() throws Exception {
        String lbArn = service.createLoadBalancer(REGION, "shared-ceiling-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String first = service.createListener(REGION, lbArn, "HTTPS", 9443, null,
                List.of(serverCertificate("first-default")), List.of(), List.of(), Map.of()).getListenerArn();
        String second = service.createListener(REGION, lbArn, "HTTPS", 8443, null,
                List.of(serverCertificate("second-default")), List.of(), List.of(), Map.of()).getListenerArn();
        List<String> filling = new ArrayList<>();
        for (int i = 0; i < ElbV2Service.CERTIFICATES_PER_LOAD_BALANCER - 1; i++) {
            filling.add(serverCertificate("filling-" + i));
        }
        service.addListenerCertificates(REGION, first, filling);
        CountDownLatch countedTheCeiling = new CountDownLatch(1);
        CountDownLatch releaseTheWrite = new CountDownLatch(1);
        pauseWriteAfterCountingTheCeiling(first, countedTheCeiling, releaseTheWrite);

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> paused = worker.submit(() ->
                    service.addListenerCertificates(REGION, first, List.of(serverCertificate("first-last"))));
            assertTrue(countedTheCeiling.await(5, TimeUnit.SECONDS), "the first add did not reach its write");
            service.addListenerCertificates(REGION, second, List.of(serverCertificate("second-last")));
            releaseTheWrite.countDown();

            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> paused.get(5, TimeUnit.SECONDS));
            assertEquals("TooManyCertificates", ((AwsException) refused.getCause()).getErrorCode());
            assertEquals(ElbV2Service.CERTIFICATES_PER_LOAD_BALANCER, countedCertificates(first, second));
            assertFalse(describedCertificates(first).contains(serverCertificate("first-last")),
                    "a refused add leaves the certificate list as it was");
        } finally {
            releaseTheWrite.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void certificateMetadataOnAnHttpListenerKeepsItsExistingRemovalBehavior() {
        String lbArn = service.createLoadBalancer(REGION, "http-cert-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String certificate = "arn:aws:iam::000000000000:server-certificate/metadata";
        String listenerArn = service.createListener(REGION, lbArn, "HTTP", 8080, null,
                List.of(certificate), List.of(), List.of(), Map.of()).getListenerArn();
        service.removeListenerCertificates(REGION, listenerArn, List.of(certificate));
        assertEquals(List.of(), describedCertificates(listenerArn));
    }

    @Test
    void modifyListenerProtocolAndCertificateRestartsListener() {
        String lbArn = service.createLoadBalancer(
                REGION, "tls-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String listenerArn = service.createListener(
                REGION, lbArn, "HTTP", 9443, null, List.of(),
                List.of(), List.of(), Map.of()).getListenerArn();
        clearInvocations(dataPlane);

        service.modifyListener(
                REGION, listenerArn, "HTTPS", null, "ELBSecurityPolicy-TLS13-1-2-2021-06",
                List.of("arn:aws:acm:us-west-2:000000000000:certificate/first"), null, null);

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.captor();
        verify(dataPlane).publishListener(listenerCaptor.capture(), eq(REGION), any(), any(), any(), any());
        assertEquals("HTTPS", listenerCaptor.getValue().getProtocol());
        assertEquals(List.of("arn:aws:acm:us-west-2:000000000000:certificate/first"),
                listenerCaptor.getValue().servedCertificates());
        verify(dataPlane, never()).recompileRules(anyString(), any());
    }

    @Test
    void identicalExplicitTlsModificationReappliesTheDataPlane() {
        String lbArn = service.createLoadBalancer(
                REGION, "tls-retry-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String first = "arn:aws:acm:us-west-2:000000000000:certificate/first";
        String replacement = "arn:aws:acm:us-west-2:000000000000:certificate/replacement";
        String listenerArn = service.createListener(REGION, lbArn, "HTTPS", 9443, null,
                List.of(first), List.of(), List.of(), Map.of()).getListenerArn();
        clearInvocations(dataPlane);

        service.modifyListener(REGION, listenerArn, null, null, null, List.of(replacement), null, null);
        assertEquals(List.of(replacement), describedCertificates(listenerArn));
        verify(dataPlane).publishListener(any(Listener.class), eq(REGION), any(), any(), any(), any());
        service.modifyListener(REGION, listenerArn, null, null, null, List.of(replacement), null, null);

        verify(dataPlane, times(2)).publishListener(any(Listener.class), eq(REGION), any(), any(), any(), any());
        assertEquals(List.of(replacement), describedCertificates(listenerArn));
        verify(dataPlane, never()).recompileRules(anyString(), any());
    }

    @Test
    void listenerCertificateLifecycleRefreshesDataPlane() {
        String lbArn = service.createLoadBalancer(
                REGION, "certificate-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String firstCertificate = "arn:aws:acm:us-west-2:000000000000:certificate/first";
        String secondCertificate = "arn:aws:acm:us-west-2:000000000000:certificate/second";
        String listenerArn = service.createListener(
                REGION, lbArn, "HTTPS", 9443, null, List.of(firstCertificate),
                List.of(), List.of(), Map.of()).getListenerArn();
        clearInvocations(dataPlane);

        service.addListenerCertificates(REGION, listenerArn, List.of(secondCertificate));
        service.removeListenerCertificates(REGION, listenerArn, List.of(secondCertificate));

        verify(dataPlane, times(2))
                .publishListener(any(Listener.class), eq(REGION), any(), any(), any(), any());
        assertEquals(List.of(firstCertificate),
                describedCertificates(listenerArn));
    }

    @Test
    void defaultRemovalWithAdditionalCertificateDoesNotRefreshAndCanRemoveAdditional() {
        String lbArn = service.createLoadBalancer(
                REGION, "default-certificate-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String first = "arn:aws:acm:us-west-2:000000000000:certificate/default";
        String additional = "arn:aws:acm:us-west-2:000000000000:certificate/additional";
        String listener = service.createListener(REGION, lbArn, "HTTPS", 9443, null,
                List.of(first), List.of(), List.of(), Map.of()).getListenerArn();
        service.addListenerCertificates(REGION, listener, List.of(additional));
        clearInvocations(dataPlane);
        AwsException rejected = assertThrows(AwsException.class,
                () -> service.removeListenerCertificates(REGION, listener, List.of(first)));
        assertEquals("OperationNotPermitted", rejected.getErrorCode());
        assertEquals(List.of(first, additional), describedCertificates(listener));
        verifyNoInteractions(dataPlane);
        service.removeListenerCertificates(REGION, listener, List.of(additional));
        assertEquals(List.of(first), describedCertificates(listener));
        verify(dataPlane).publishListener(any(Listener.class), eq(REGION), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"HTTPS,", "HTTPS, ELBSecurityPolicy-TLS13-1-2-2021-06",
            "TLS,", "TLS, ELBSecurityPolicy-TLS13-1-2-2021-06"})
    void initializeStorageRestoresEncryptedListenerCertificateAndSslPolicy(String protocol, String sslPolicy) {
        SharedStorageFactory storageFactory = new SharedStorageFactory();
        ElbV2Service first = serviceWithStorage(
                storageFactory, mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        String lbArn = first.createLoadBalancer(
                REGION, "persisted-https-lb", "internal", protocol.equals("TLS") ? "network" : "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String certificateArn = "arn:aws:acm:us-west-2:000000000000:certificate/persisted";
        String listenerArn = first.createListener(
                REGION, lbArn, protocol, 9443, sslPolicy,
                List.of(certificateArn), List.of(), List.of(), Map.of()).getListenerArn();

        ElbV2DataPlane reloadedDataPlane = mock(ElbV2DataPlane.class);
        ElbV2Service reloaded = serviceWithStorage(storageFactory, reloadedDataPlane, mock(ElbV2HealthChecker.class));
        reloaded.restorePersistedRuntime();

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.captor();
        verify(reloadedDataPlane).publishListener(listenerCaptor.capture(), eq(REGION), any(), any(), any(), any());
        assertEquals(listenerArn, listenerCaptor.getValue().getListenerArn());
        assertEquals(protocol, listenerCaptor.getValue().getProtocol());
        assertEquals(List.of(certificateArn), listenerCaptor.getValue().servedCertificates());
        Listener described = reloaded.describeListeners(REGION, lbArn, List.of(listenerArn)).getFirst();
        assertEquals(sslPolicy == null ? "ELBSecurityPolicy-2016-08" : sslPolicy,
                described.getSslPolicy());
    }

    @ParameterizedTest
    @CsvSource({"HTTPS, HTTP, application", "TLS, TCP, network"})
    void storageReloadPreservesRemovedAndReplacedListenerSecuritySettings(
            String encrypted, String plain, String type) {
        SharedStorageFactory storageFactory = new SharedStorageFactory();
        ElbV2Service first = serviceWithStorage(
                storageFactory, mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        String lb = first.createLoadBalancer(REGION, "protocol-reload", "internal", type, "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        String arn = first.createListener(REGION, lb, encrypted, 9443, null,
                List.of(HELD_CERTIFICATE), List.of(), List.of(), Map.of()).getListenerArn();
        first.modifyListener(REGION, arn, plain, null, null, null, null, null);

        ElbV2Service plainReload = serviceWithStorage(
                storageFactory, mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        Listener plainListener = plainReload.describeListeners(REGION, lb, List.of(arn)).getFirst();
        assertEquals(plain, plainListener.getProtocol());
        assertNull(plainListener.getSslPolicy());
        assertTrue(plainListener.servedCertificates().isEmpty());
        plainReload.modifyListener(REGION, arn, encrypted, null, "ELBSecurityPolicy-2016-08",
                List.of(OTHER_CERTIFICATE), null, null);

        ElbV2Service encryptedReload = serviceWithStorage(
                storageFactory, mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        Listener encryptedListener = encryptedReload.describeListeners(REGION, lb, List.of(arn)).getFirst();
        assertEquals(encrypted, encryptedListener.getProtocol());
        assertEquals("ELBSecurityPolicy-2016-08", encryptedListener.getSslPolicy());
        assertEquals(List.of(OTHER_CERTIFICATE), encryptedListener.servedCertificates());
    }

    @Test
    void modifyListenerDefaultActionsRecompilesRulesWithoutRestartingListener() {
        String lbArn = service.createLoadBalancer(
                REGION, "sample-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String oldTgArn = createTargetGroup("sample-old-tg");
        String newTgArn = createTargetGroup("sample-new-tg");
        String listenerArn = service.createListener(
                REGION, lbArn, "HTTP", 9999, null, List.of(),
                List.of(forwardAction(oldTgArn)), List.of(), Map.of()).getListenerArn();
        clearInvocations(dataPlane);

        service.modifyListener(
                REGION, listenerArn, null, null, null, null,
                List.of(forwardAction(newTgArn)), null);

        ArgumentCaptor<Supplier<List<Rule>>> rulesCaptor = ArgumentCaptor.captor();
        verify(dataPlane).recompileRules(eq(listenerArn), rulesCaptor.capture());
        verify(dataPlane, never()).removeListener(anyString(), any(), any());
        verify(dataPlane, never()).publishListener(any(Listener.class), anyString(), any(), any(), any(), any());

        Rule defaultRule = rulesCaptor.getValue().get().stream()
                .filter(Rule::isDefault)
                .findFirst()
                .orElseThrow();
        assertEquals(newTgArn, defaultRule.getActions().getFirst().getTargetGroupArn());

        TargetGroup oldTargetGroup = service.describeTargetGroups(REGION, null, List.of(oldTgArn), null).getFirst();
        TargetGroup newTargetGroup = service.describeTargetGroups(REGION, null, List.of(newTgArn), null).getFirst();
        assertFalse(oldTargetGroup.getLoadBalancerArns().contains(lbArn));
        assertTrue(newTargetGroup.getLoadBalancerArns().contains(lbArn));
    }

    /**
     * Creating, modifying and deleting a rule change which target groups the load balancer routes to while holding
     * the load balancer, as listener changes do: unlinking the groups nothing routes to any more reads every rule of
     * the load balancer, so a rule changed beside it unlocked could have the link of a group it forwards to dropped.
     */
    @ParameterizedTest
    @ValueSource(strings = {"create", "modify", "delete"})
    void aRuleChangeWaitsForItsLoadBalancerAndLeavesExactlyTheGroupsItForwardsToLinked(String change)
            throws Exception {
        String fallback = createTargetGroup("rule-lock-default-" + change);
        String first = createTargetGroup("rule-lock-first-" + change);
        String second = createTargetGroup("rule-lock-second-" + change);
        LoadBalancer lb = service.createLoadBalancer(REGION, "rule-lock-" + change, "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of());
        String listener = service.createListener(REGION, lb.getLoadBalancerArn(), "HTTP", 80, null, List.of(),
                List.of(forwardAction(fallback)), List.of(), Map.of()).getListenerArn();
        Rule rule = "create".equals(change) ? null : service.createRule(REGION, listener,
                List.of(pathPattern("/app/*")), 10, List.of(forwardAction(first)), Map.of());

        assertWaitsFor(lb, () -> {
            switch (change) {
                case "create" -> service.createRule(REGION, listener, List.of(pathPattern("/app/*")), 10,
                        List.of(forwardAction(first)), Map.of());
                case "modify" -> service.modifyRule(REGION, rule.getRuleArn(), null,
                        List.of(forwardAction(second)));
                default -> service.deleteRule(REGION, rule.getRuleArn());
            }
        }, () -> { });

        assertEquals(List.of(lb.getLoadBalancerArn()), loadBalancersOf(fallback));
        assertEquals("create".equals(change) ? List.of(lb.getLoadBalancerArn()) : List.of(), loadBalancersOf(first));
        assertEquals("modify".equals(change) ? List.of(lb.getLoadBalancerArn()) : List.of(), loadBalancersOf(second));
    }

    private List<String> loadBalancersOf(String targetGroupArn) {
        return service.describeTargetGroups(REGION, null, List.of(targetGroupArn), null).getFirst()
                .getLoadBalancerArns();
    }

    /**
     * Runs {@code change} on a worker while this thread holds {@code lock}, failing unless it blocks behind
     * this one, and returns once it has gone through. {@code whileBlocked} runs with the worker still waiting.
     */
    private void assertWaitsFor(Object lock, Runnable change, Runnable whileBlocked) throws Exception {
        AtomicReference<Thread> writer = new AtomicReference<>();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> write;
            synchronized (lock) {
                write = worker.submit(() -> {
                    writer.set(Thread.currentThread());
                    change.run();
                });
                ThreadStates.awaitBlockedBehind(writer::get, Thread.currentThread(), write, Duration.ofSeconds(5));
                whileBlocked.run();
            }
            write.get(5, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 65535})
    void gatewayListenerRejectsExplicitPortWithoutPublication(int port) {
        String lbArn = service.createLoadBalancer(REGION, "gateway-port", "internal", "gateway", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        clearInvocations(dataPlane);

        AwsException createError = assertThrows(AwsException.class, () -> service.createListener(
                REGION, lbArn, "GENEVE", port, null, List.of(), List.of(), List.of(), Map.of()));
        assertEquals("InvalidConfigurationRequest", createError.getErrorCode());
        assertTrue(service.describeListeners(REGION, lbArn, null).isEmpty());
        verifyNoInteractions(dataPlane);

        Listener listener = service.createListener(REGION, lbArn, null, null, null,
                List.of(), List.of(), List.of(), Map.of());
        String originalProtocol = listener.getProtocol();
        clearInvocations(dataPlane);
        AwsException modifyError = assertThrows(AwsException.class, () -> service.modifyListener(
                REGION, listener.getListenerArn(), "TCP", port, null, null, null, null));
        assertEquals("InvalidConfigurationRequest", modifyError.getErrorCode());
        assertNull(listener.getPort());
        assertEquals(originalProtocol, listener.getProtocol());
        verifyNoInteractions(dataPlane);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GENEVE", "TCP", ""})
    void gatewayListenerRejectsExplicitProtocolWithoutPublication(String protocol) {
        String lbArn = service.createLoadBalancer(REGION, "gateway-protocol", "internal", "gateway", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        clearInvocations(dataPlane);

        AwsException error = assertThrows(AwsException.class, () -> service.createListener(
                REGION, lbArn, protocol, null, null, List.of(), List.of(), List.of(), Map.of()));

        assertEquals("InvalidConfigurationRequest", error.getErrorCode());
        assertTrue(service.describeListeners(REGION, lbArn, null).isEmpty());
        verifyNoInteractions(dataPlane);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GENEVE", "TCP", ""})
    void gatewayListenerRejectsProtocolUpdateWithoutMutation(String protocol) {
        String lbArn = service.createLoadBalancer(REGION, "gateway-protocol", "internal", "gateway", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        Listener listener = service.createListener(REGION, lbArn, null, null, null,
                List.of(), List.of(), List.of(), Map.of());
        String originalProtocol = listener.getProtocol();
        clearInvocations(dataPlane);

        AwsException error = assertThrows(AwsException.class, () -> service.modifyListener(
                REGION, listener.getListenerArn(), protocol, null, null, null, null, null));

        assertEquals("InvalidConfigurationRequest", error.getErrorCode());
        assertEquals(originalProtocol, listener.getProtocol());
        assertNull(listener.getPort());
        verifyNoInteractions(dataPlane);
    }

    @Test
    void gatewayListenerOmittedPortAllowsActionUpdate() {
        String lbArn = service.createLoadBalancer(REGION, "gateway-actions", "internal", "gateway", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        String oldTarget = createTargetGroup("gateway-old");
        String newTarget = createTargetGroup("gateway-new");
        Listener listener = service.createListener(REGION, lbArn, null, null, null,
                List.of(), List.of(forwardAction(oldTarget)), List.of(), Map.of());
        assertEquals("GENEVE", listener.getProtocol());

        service.modifyListener(REGION, listener.getListenerArn(), null, null, null, null,
                List.of(forwardAction(newTarget)), null);

        assertNull(listener.getPort());
        assertEquals("GENEVE", listener.getProtocol());
        assertEquals(newTarget, listener.getDefaultActions().getFirst().getTargetGroupArn());
        assertEquals(newTarget, service.describeRules(REGION, listener.getListenerArn(), null).getFirst()
                .getActions().getFirst().getTargetGroupArn());
    }

    @Test
    void modifyListenerPortRestartsListener() {
        String lbArn = service.createLoadBalancer(
                REGION, "sample-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String tgArn = createTargetGroup("sample-tg");
        String listenerArn = service.createListener(
                REGION, lbArn, "HTTP", 9999, null, List.of(),
                List.of(forwardAction(tgArn)), List.of(), Map.of()).getListenerArn();
        clearInvocations(dataPlane);

        service.modifyListener(REGION, listenerArn, null, 10000, null, null, null, null);

        verify(dataPlane).publishListener(any(Listener.class), eq(REGION), any(), any(), any(), any());
        verify(dataPlane, never()).removeListener(anyString(), any(), any());
    }

    @Test
    void setRulePrioritiesIgnoresPrioritiesHeldOnOtherListeners() {
        String tgArn = createTargetGroup("sample-tg");
        String publicListener = createListener("public-lb", tgArn);
        String internalListener = createListener("internal-lb", tgArn);
        service.createRule(REGION, publicListener, List.of(pathPattern("/signup/*")),
                100, List.of(forwardAction(tgArn)), Map.of());
        Rule moved = service.createRule(REGION, internalListener, List.of(pathPattern("/documents/*")),
                230, List.of(forwardAction(tgArn)), Map.of());

        service.setRulePriorities(REGION, Map.of(moved.getRuleArn(), 100));

        assertEquals("100", service.describeRules(REGION, null, List.of(moved.getRuleArn())).getFirst().getPriority());
    }

    @Test
    void describeRulesRequiresEveryExplicitArn() {
        String tgArn = createTargetGroup("rule-lookup-tg");
        String listener = createListener("rule-lookup-lb", tgArn);
        Rule retained = service.createRule(REGION, listener, List.of(pathPattern("/a/*")),
                100, List.of(forwardAction(tgArn)), Map.of());
        Rule removed = service.createRule(REGION, listener, List.of(pathPattern("/b/*")),
                110, List.of(forwardAction(tgArn)), Map.of());
        service.deleteRule(REGION, removed.getRuleArn());

        for (List<String> requested : List.of(List.of(removed.getRuleArn()),
                List.of(retained.getRuleArn(), removed.getRuleArn()),
                List.of(removed.getRuleArn(), retained.getRuleArn()))) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.describeRules(REGION, null, requested));
            assertEquals("RuleNotFound", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
        }
        assertEquals(List.of(retained), service.describeRules(REGION, null, List.of(retained.getRuleArn())));
        assertEquals(2, service.describeRules(REGION, listener, List.of()).size());
    }

    @Test
    void setRulePrioritiesChecksEachListenerOnlyAgainstItsOwnRules() {
        String tgArn = createTargetGroup("sample-tg");
        String firstListener = createListener("first-lb", tgArn);
        String secondListener = createListener("second-lb", tgArn);
        Rule first = service.createRule(REGION, firstListener, List.of(pathPattern("/a/*")),
                10, List.of(forwardAction(tgArn)), Map.of());
        service.createRule(REGION, secondListener, List.of(pathPattern("/b/*")),
                100, List.of(forwardAction(tgArn)), Map.of());
        Rule second = service.createRule(REGION, secondListener, List.of(pathPattern("/c/*")),
                20, List.of(forwardAction(tgArn)), Map.of());

        service.setRulePriorities(REGION, Map.of(first.getRuleArn(), 100, second.getRuleArn(), 200));

        assertEquals("100", service.describeRules(REGION, null, List.of(first.getRuleArn())).getFirst().getPriority());
        assertEquals("200", service.describeRules(REGION, null, List.of(second.getRuleArn())).getFirst().getPriority());
    }

    @Test
    void setRulePrioritiesRejectsPriorityHeldOnSameListener() {
        String tgArn = createTargetGroup("sample-tg");
        String listenerArn = createListener("sample-lb", tgArn);
        service.createRule(REGION, listenerArn, List.of(pathPattern("/a/*")),
                100, List.of(forwardAction(tgArn)), Map.of());
        Rule moved = service.createRule(REGION, listenerArn, List.of(pathPattern("/b/*")),
                230, List.of(forwardAction(tgArn)), Map.of());

        AwsException e = assertThrows(AwsException.class,
                () -> service.setRulePriorities(REGION, Map.of(moved.getRuleArn(), 100)));

        assertEquals("PriorityInUse", e.getErrorCode());
        assertEquals("230", service.describeRules(REGION, null, List.of(moved.getRuleArn())).getFirst().getPriority());
    }

    @Test
    void setRulePrioritiesRejectsDuplicatePrioritiesForSameListener() {
        String tgArn = createTargetGroup("sample-tg");
        String listenerArn = createListener("sample-lb", tgArn);
        Rule first = service.createRule(REGION, listenerArn, List.of(pathPattern("/a/*")),
                10, List.of(forwardAction(tgArn)), Map.of());
        Rule second = service.createRule(REGION, listenerArn, List.of(pathPattern("/b/*")),
                20, List.of(forwardAction(tgArn)), Map.of());

        AwsException e = assertThrows(AwsException.class,
                () -> service.setRulePriorities(REGION, Map.of(first.getRuleArn(), 50, second.getRuleArn(), 50)));

        assertEquals("PriorityInUse", e.getErrorCode());
        assertEquals("10", service.describeRules(REGION, null, List.of(first.getRuleArn())).getFirst().getPriority());
        assertEquals("20", service.describeRules(REGION, null, List.of(second.getRuleArn())).getFirst().getPriority());
    }

    @Test
    void setRulePrioritiesAllowsSwappingPrioritiesOnSameListener() {
        String tgArn = createTargetGroup("sample-tg");
        String listenerArn = createListener("sample-lb", tgArn);
        Rule first = service.createRule(REGION, listenerArn, List.of(pathPattern("/a/*")),
                10, List.of(forwardAction(tgArn)), Map.of());
        Rule second = service.createRule(REGION, listenerArn, List.of(pathPattern("/b/*")),
                20, List.of(forwardAction(tgArn)), Map.of());

        service.setRulePriorities(REGION, Map.of(first.getRuleArn(), 20, second.getRuleArn(), 10));

        assertEquals("20", service.describeRules(REGION, null, List.of(first.getRuleArn())).getFirst().getPriority());
        assertEquals("10", service.describeRules(REGION, null, List.of(second.getRuleArn())).getFirst().getPriority());
    }

    @Test
    void createLoadBalancerUsesConfiguredHostnameForDnsSuffix() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(Optional.of("floci"));
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elbv2()).thenReturn(mock(EmulatorConfig.ElbV2ServiceConfig.class));
        service.config = config;

        String dnsName = service.createLoadBalancer(
                REGION, "sample-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getDnsName();

        assertTrue(dnsName.endsWith(".elb.floci"));
    }

    @Test
    void initializeStorageReloadsPersistedResourcesAndRebuildsIndexes() {
        SharedStorageFactory storageFactory = new SharedStorageFactory();
        ElbV2DataPlane firstDataPlane = mock(ElbV2DataPlane.class);
        ElbV2HealthChecker firstHealthChecker = mock(ElbV2HealthChecker.class);
        ElbV2Service first = serviceWithStorage(storageFactory, firstDataPlane, firstHealthChecker);
        String lbArn = first.createLoadBalancer(
                REGION, "persisted-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of("owner", "platform")).getLoadBalancerArn();
        String tgArn = first.createTargetGroup(
                REGION, "persisted-tg", "HTTP", "HTTP1", 8080, "vpc-a", "instance",
                "HTTP", "traffic-port", true, "/health", 15, 5, 3, 2, "200",
                "ipv4", Map.of("tier", "web")).getTargetGroupArn();
        TargetDescription target = new TargetDescription();
        target.setId("i-1234567890abcdef0");
        target.setPort(8080);
        first.registerTargets(REGION, tgArn, List.of(target));
        String listenerArn = first.createListener(
                REGION, lbArn, "HTTP", 9080, null, List.of(),
                List.of(forwardAction(tgArn)), List.of(), Map.of("listener", "frontdoor")).getListenerArn();
        Rule rule = first.createRule(
                REGION, listenerArn, List.of(pathPattern("/api/*")),
                10, List.of(forwardAction(tgArn)), Map.of("rule", "api"));
        first.addTags(List.of(lbArn, tgArn, listenerArn, rule.getRuleArn()), Map.of("env", "test"));

        ElbV2DataPlane reloadedDataPlane = mock(ElbV2DataPlane.class);
        ElbV2HealthChecker reloadedHealthChecker = mock(ElbV2HealthChecker.class);
        ElbV2Service reloaded = serviceWithStorage(storageFactory, reloadedDataPlane, reloadedHealthChecker);

        assertEquals(lbArn, reloaded.describeLoadBalancers(REGION, null, List.of("persisted-lb"), null, null)
                .getFirst().getLoadBalancerArn());
        TargetGroup reloadedTargetGroup = reloaded.describeTargetGroups(REGION, lbArn, null, null).getFirst();
        assertEquals(tgArn, reloadedTargetGroup.getTargetGroupArn());
        assertEquals(List.of(lbArn), reloadedTargetGroup.getLoadBalancerArns());
        assertEquals("i-1234567890abcdef0", reloadedTargetGroup.getTargets().getFirst().getId());
        Listener reloadedListener = reloaded.describeListeners(REGION, lbArn, null).getFirst();
        assertEquals(listenerArn, reloadedListener.getListenerArn());
        List<Rule> reloadedRules = reloaded.describeRules(REGION, listenerArn, null);
        assertEquals(2, reloadedRules.size());
        assertTrue(reloadedRules.stream().anyMatch(Rule::isDefault));
        assertTrue(reloadedRules.stream().anyMatch(candidate -> "10".equals(candidate.getPriority())));
        assertEquals("test", reloaded.describeTags(List.of(lbArn)).get(lbArn).get("env"));
        assertThrows(AwsException.class, () -> reloaded.deleteTargetGroup(REGION, tgArn));

        // Data-plane and health-check startup is deliberately not part of construction (#1913).
        reloaded.restorePersistedRuntime();
        verify(reloadedHealthChecker).startMonitoring(any(TargetGroup.class));
        ArgumentCaptor<List<TargetDescription>> targetsCaptor = ArgumentCaptor.captor();
        verify(reloadedHealthChecker).addTargets(eq(tgArn), targetsCaptor.capture(), any(TargetGroup.class));
        assertEquals("i-1234567890abcdef0", targetsCaptor.getValue().getFirst().getId());
        assertEquals(8080, targetsCaptor.getValue().getFirst().getPort());
        verify(reloadedDataPlane).publishListener(any(Listener.class), eq(REGION), any(), any(), any(), any());

        reloaded.removeTags(List.of(rule.getRuleArn()), List.of("env"));
        ElbV2Service updatedReload = serviceWithStorage(storageFactory, mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        assertFalse(updatedReload.describeTags(List.of(rule.getRuleArn()))
                .get(rule.getRuleArn()).containsKey("env"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void restoreRejectsNegativeCeilingBeforeTouchingRuntime(boolean persistedGroup) {
        SharedStorageFactory storageFactory = new SharedStorageFactory();
        if (persistedGroup) {
            ElbV2Service first = serviceWithStorage(storageFactory,
                    mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
            first.createTargetGroup(REGION, "saved-group", "HTTP", "HTTP1", 8080,
                    "vpc-a", "instance", "HTTP", "traffic-port", true, "/health",
                    15, 5, 3, 2, "200", "ipv4", Map.of());
        }
        ElbV2DataPlane dataPlane = mock(ElbV2DataPlane.class);
        ElbV2HealthChecker healthChecker = mock(ElbV2HealthChecker.class);
        ElbV2Service reloaded = serviceWithStorage(storageFactory, dataPlane, healthChecker);
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElbV2ServiceConfig elbv2 = mock(EmulatorConfig.ElbV2ServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elbv2()).thenReturn(elbv2);
        when(elbv2.maxHealthCheckIntervalMillis()).thenReturn(-1L);
        reloaded.config = config;

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                reloaded::restorePersistedRuntime);

        assertEquals("floci.services.elbv2.max-health-check-interval-millis must not be negative",
                failure.getMessage());
        verifyNoInteractions(dataPlane, healthChecker);
    }

    @Test
    void initializeStorageDoesNotTouchCollaborators() {
        // #1913: ElbV2DataPlane.binding() calls back into this service, and during @PostConstruct the
        // ApplicationScoped context has no instance yet — so CDI re-enters bean creation and recurses
        // until the stack (or, before the storage dedupe in #1931, the heap) is gone. Nothing reachable
        // from initializeStorage() may call an injected collaborator. A mock cannot reproduce the
        // recursion, since it never calls back, so assert the absence of the interaction instead.
        SharedStorageFactory storageFactory = new SharedStorageFactory();
        ElbV2Service first = serviceWithStorage(storageFactory, mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        String lbArn = first.createLoadBalancer(
                REGION, "recursion-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String tgArn = first.createTargetGroup(
                REGION, "recursion-tg", "HTTP", "HTTP1", 8080, "vpc-a", "instance",
                "HTTP", "traffic-port", true, "/health", 15, 5, 3, 2, "200",
                "ipv4", Map.of()).getTargetGroupArn();
        String listenerArn = first.createListener(
                REGION, lbArn, "HTTP", 9090, null, List.of(),
                List.of(forwardAction(tgArn)), List.of(), Map.of()).getListenerArn();

        ElbV2DataPlane reloadedDataPlane = mock(ElbV2DataPlane.class);
        ElbV2HealthChecker reloadedHealthChecker = mock(ElbV2HealthChecker.class);
        ElbV2Service reloaded = serviceWithStorage(storageFactory, reloadedDataPlane, reloadedHealthChecker);

        verifyNoInteractions(reloadedDataPlane, reloadedHealthChecker);

        reloaded.restorePersistedRuntime();

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.captor();
        verify(reloadedDataPlane).publishListener(listenerCaptor.capture(), eq(REGION), any(), any(), any(), any());
        assertEquals(listenerArn, listenerCaptor.getValue().getListenerArn());
        verify(reloadedHealthChecker).startMonitoring(any(TargetGroup.class));
    }

    @Test
    void restorePersistedRuntimeStartsPersistedListenersWithoutTargetGroups() {
        SharedStorageFactory storageFactory = new SharedStorageFactory();
        ElbV2Service first = serviceWithStorage(storageFactory, mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        String lbArn = first.createLoadBalancer(
                REGION, "listener-only-lb", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        String listenerArn = first.createListener(
                REGION, lbArn, "HTTP", 8080, null, List.of(),
                List.of(), List.of(), Map.of()).getListenerArn();

        ElbV2DataPlane reloadedDataPlane = mock(ElbV2DataPlane.class);
        ElbV2Service reloaded = serviceWithStorage(storageFactory, reloadedDataPlane, mock(ElbV2HealthChecker.class));
        reloaded.restorePersistedRuntime();

        ArgumentCaptor<Listener> listenerCaptor = ArgumentCaptor.captor();
        verify(reloadedDataPlane).publishListener(listenerCaptor.capture(), eq(REGION), any(), any(), any(), any());
        assertEquals(listenerArn, listenerCaptor.getValue().getListenerArn());
    }

    @Test
    void modifyListenerAttributesValidatesTcpIdleTimeoutRange() {
        String lb = service.createLoadBalancer(REGION, "nlb-attr", "internal", "network", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        Listener listener = service.createListener(REGION, lb, "TCP", 9876, null,
                List.of(), List.of(), List.of(), Map.of());
        String listenerArn = listener.getListenerArn();

        AwsException tooLow = assertThrows(AwsException.class, () ->
                service.modifyListenerAttributes(REGION, listenerArn, Map.of("tcp.idle_timeout.seconds", "1")));
        assertEquals("InvalidConfigurationRequest", tooLow.getErrorCode());

        AwsException tooHigh = assertThrows(AwsException.class, () ->
                service.modifyListenerAttributes(REGION, listenerArn, Map.of("tcp.idle_timeout.seconds", "6001")));
        assertEquals("InvalidConfigurationRequest", tooHigh.getErrorCode());

        AwsException nonNumeric = assertThrows(AwsException.class, () ->
                service.modifyListenerAttributes(REGION, listenerArn, Map.of("tcp.idle_timeout.seconds", "abc")));
        assertEquals("InvalidConfigurationRequest", nonNumeric.getErrorCode());

        service.modifyListenerAttributes(REGION, listenerArn, Map.of("tcp.idle_timeout.seconds", "120"));
        assertEquals("120", service.describeListenerAttributes(REGION, listenerArn).get("tcp.idle_timeout.seconds"));
    }

    @Test
    void deleteListenerIsIgnoredForRegionWithNoListeners() {
        String emptyRegion = "eu-central-1";

        service.deleteListener(emptyRegion, "arn:aws:elasticloadbalancing:" + emptyRegion
                + ":000000000000:listener/app/sample-lb/1111111111111111/2222222222222222");

        assertTrue(service.describeListeners(emptyRegion, null, null).isEmpty());
        verifyNoInteractions(dataPlane);
    }

    @Test
    void deleteLoadBalancerIsIgnoredForRegionWithNoLoadBalancers() {
        String emptyRegion = "eu-central-1";

        service.deleteLoadBalancer(emptyRegion, "arn:aws:elasticloadbalancing:" + emptyRegion
                + ":000000000000:loadbalancer/app/sample-lb/1111111111111111");

        assertTrue(service.describeLoadBalancers(emptyRegion, null, null, null, null).isEmpty());
        verifyNoInteractions(dataPlane);
    }

    @Test
    void describeTargetHealthReturnsUnusedForExplicitUnregisteredTarget() {
        String tgArn = createTargetGroup("sample-tg");
        TargetDescription target = new TargetDescription();
        target.setId("i-1234567890abcdef0");
        target.setPort(9999);

        TargetHealth health = service.describeTargetHealth(REGION, tgArn, List.of(target)).getFirst();

        assertEquals("unused", health.getState());
        assertEquals("Target.NotRegistered", health.getReason());
        assertEquals("Target is not registered to the target group", health.getDescription());
    }

    @Test
    void describeTargetHealthMatchesAFilterTargetWithoutPortOnTheGroupPort() {
        String tgArn = createTargetGroup("filter-default-port-tg");
        service.registerTargets(REGION, tgArn, List.of(target("i-default", 9999)));
        when(healthChecker.getHealth(tgArn, "i-default", 9999))
                .thenReturn(new ElbV2HealthChecker.TargetHealthStatus("healthy", null, null));

        TargetHealth health = service.describeTargetHealth(
                REGION, tgArn, List.of(target("i-default", null))).getFirst();

        assertEquals("healthy", health.getState());
        assertNull(health.getReason());
        assertEquals("9999", health.getHealthCheckPort());
    }

    @Test
    void registerTargetsRejectsLinkLocalAndMetadataAddresses() {
        String tgArn = createTargetGroup("metadata-tg");

        for (String address : List.of("169.254.169.254", "169.254.170.2", "fe80::1", "fd00:ec2::254")) {
            TargetDescription target = new TargetDescription();
            target.setId(address);
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.registerTargets(REGION, tgArn, List.of(target)), address);
            assertEquals("InvalidTarget", ex.getErrorCode());
        }
        assertTrue(service.describeTargetGroups(REGION, null, List.of(tgArn), null).getFirst().getTargets().isEmpty());
        verify(healthChecker, never()).addTargets(eq(tgArn), anyList(), any(TargetGroup.class));
    }

    @Test
    void registerTargetsStillAcceptsLoopbackAndPrivateAddresses() {
        String tgArn = createTargetGroup("local-tg");

        for (String address : List.of("127.0.0.1", "10.0.0.5", "172.17.0.2", "192.168.1.10")) {
            TargetDescription target = new TargetDescription();
            target.setId(address);
            service.registerTargets(REGION, tgArn, List.of(target));
        }
        assertEquals(4, service.describeTargetGroups(REGION, null, List.of(tgArn), null).getFirst().getTargets().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"100.64.0.1", "100.100.100.200", "100.127.255.254"})
    void registerTargetsAcceptsCarrierGradeIpAddresses(String address) {
        TargetGroup group = service.createTargetGroup(
                REGION, "carrier-grade-tg", "HTTP", "HTTP1", 9999, "vpc-a", "ip",
                "HTTP", "traffic-port", true, "/v1/ready", 30, 5, 5, 2, "200", "ipv4", Map.of());
        TargetDescription target = new TargetDescription();
        target.setId(address);

        service.registerTargets(REGION, group.getTargetGroupArn(), List.of(target));

        assertEquals(List.of(address), service.describeTargetGroups(REGION, null,
                List.of(group.getTargetGroupArn()), null).getFirst().getTargets().stream()
                .map(TargetDescription::getId).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registerTargetsUsesEffectivePortForIdentity(boolean initiallyExplicit) {
        String tgArn = createTargetGroup("default-port-tg");
        TargetDescription original = target("i-default", initiallyExplicit ? 9999 : null);
        TargetDescription replacement = target("i-default", initiallyExplicit ? null : 9999);
        TargetDescription override = target("i-default", 10000);
        service.registerTargets(REGION, tgArn, List.of(original, override));

        service.registerTargets(REGION, tgArn, List.of(replacement));

        List<TargetDescription> registered = service.describeTargetGroups(
                REGION, null, List.of(tgArn), null).getFirst().getTargets();
        assertEquals(2, registered.size());
        assertTrue(registered.stream().allMatch(t -> "i-default".equals(t.getId())));
        List<Integer> ports = registered.stream().map(TargetDescription::getPort).toList();
        assertTrue(ports.contains(10000));
        assertTrue(ports.contains(9999));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deregisterTargetsMatchesDefaultPortWithoutRemovingAnOverride(boolean initiallyExplicit) {
        String tgArn = createTargetGroup("remove-default-port-tg");
        TargetDescription original = target("i-default", initiallyExplicit ? 9999 : null);
        TargetDescription override = target("i-default", 10000);
        service.registerTargets(REGION, tgArn, List.of(original, override));
        TargetDescription removal = target("i-default", initiallyExplicit ? null : 9999);

        service.deregisterTargets(REGION, tgArn, List.of(removal));
        service.deregisterTargets(REGION, tgArn, List.of(removal));

        List<TargetDescription> registered = service.describeTargetGroups(
                REGION, null, List.of(tgArn), null).getFirst().getTargets();
        assertEquals(1, registered.size());
        assertEquals("i-default", registered.getFirst().getId());
        assertEquals(10000, registered.getFirst().getPort());
        TargetHealth removed = service.describeTargetHealth(REGION, tgArn, List.of(removal)).getFirst();
        assertEquals("unused", removed.getState());
        assertEquals("Target.NotRegistered", removed.getReason());
        assertEquals("9999", removed.getHealthCheckPort());
        verify(healthChecker, times(2)).removeTargets(eq(tgArn), eq(List.of(removal)), any(TargetGroup.class));
    }

    /** Overlapping registrations lose none of their targets, and a read beside them is of a whole list. */
    @Test
    void overlappingRegisterTargetsKeepEveryTargetAndLeaveNoHoleInTheList() throws Exception {
        List<String> ids = List.of("10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4", "10.0.0.5");
        when(healthChecker.getHealth(anyString(), anyString(), anyInt()))
                .thenReturn(new ElbV2HealthChecker.TargetHealthStatus("healthy", null, null));
        ExecutorService workers = Executors.newFixedThreadPool(ids.size() + 1);
        try {
            for (int round = 0; round < 40; round++) {
                String arn = createTargetGroup("overlapping-register-" + round);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> calls = new ArrayList<>();
                for (String id : ids) {
                    calls.add(workers.submit(() -> {
                        start.await();
                        service.registerTargets(REGION, arn, List.of(target(id, 9999)));
                        return null;
                    }));
                }
                Future<?> reads = workers.submit(() -> {
                    start.await();
                    for (int read = 0; read < 50; read++) {
                        service.describeTargetHealth(REGION, arn, null);
                    }
                    return null;
                });
                start.countDown();
                for (Future<?> call : calls) {
                    call.get(10, TimeUnit.SECONDS);
                }
                reads.get(10, TimeUnit.SECONDS);
                assertEquals(ids, storedGroup(arn).getTargets().stream()
                        .map(TargetDescription::getId).sorted().toList(), "round " + round);
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"register", "deregister"})
    void aTargetChangeWaitsForItsTargetGroup(String change) throws Exception {
        String arn = createTargetGroup("target-lock-" + change);
        TargetDescription registered = target("10.0.0.7", 9999);
        service.registerTargets(REGION, arn, List.of(registered));
        TargetGroup group = storedGroup(arn);
        clearInvocations(healthChecker);

        assertWaitsFor(group, () -> targetOperation(change, arn, List.of("register".equals(change)
                ? target("10.0.0.8", 9999) : registered)), () -> verifyNoInteractions(healthChecker));

        assertEquals("register".equals(change) ? 2 : 0, storedGroup(arn).getTargets().size());
    }

    /** A group saved with a hole in its list is restored without it, and the repaired list is saved. */
    @Test
    void aTargetGroupSavedWithAHoleInItsListIsRestoredWithoutIt(@TempDir Path dir) {
        ElbV2Service first = serviceWithStorage(new PersistentStorageFactory(dir), dataPlane, healthChecker);
        String arn = first.createTargetGroup(REGION, "saved-with-a-hole", "HTTP", "HTTP1", 9999,
                "vpc-a", "instance", "HTTP", "traffic-port", true, "/v1/ready",
                30, 5, 5, 2, "200", "ipv4", Map.of()).getTargetGroupArn();
        first.registerTargets(REGION, arn, List.of(target("10.0.0.9", 9999)));
        first.describeTargetGroups(REGION, null, List.of(arn), null).getFirst().getTargets().add(null);
        first.modifyTargetGroup(REGION, arn, null, null, null, "/changed", null, null, null, null, null);

        ElbV2HealthChecker reloadedHealthChecker = mock(ElbV2HealthChecker.class);
        when(reloadedHealthChecker.getHealth(arn, "10.0.0.9", 9999))
                .thenReturn(new ElbV2HealthChecker.TargetHealthStatus("healthy", null, null));
        ElbV2Service reloaded = serviceWithStorage(new PersistentStorageFactory(dir),
                mock(ElbV2DataPlane.class), reloadedHealthChecker);
        reloaded.restorePersistedRuntime();

        assertEquals(List.of("10.0.0.9"), registeredIds(reloaded, arn));
        assertEquals(1, reloaded.describeTargetHealth(REGION, arn, null).size());
        ArgumentCaptor<List<TargetDescription>> restored = ArgumentCaptor.captor();
        verify(reloadedHealthChecker).addTargets(eq(arn), restored.capture(), any(TargetGroup.class));
        assertFalse(restored.getValue().contains(null));

        ElbV2Service afterRepair = serviceWithStorage(new PersistentStorageFactory(dir),
                mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        assertEquals(List.of("10.0.0.9"), registeredIds(afterRepair, arn));
    }

    private static List<String> registeredIds(ElbV2Service service, String targetGroupArn) {
        return service.describeTargetGroups(REGION, null, List.of(targetGroupArn), null).getFirst()
                .getTargets().stream().map(TargetDescription::getId).toList();
    }

    @Test
    void aDeregisteredTargetDrainsForItsDelayThenLeaves() {
        DrainingGroup group = drainingGroup("60");

        service.deregisterTargets(REGION, group.arn(), List.of(target("i-draining", null)));

        assertTrue(group.group().getTargets().isEmpty());
        assertDraining(group.health());
        assertDraining(group.targetHealth());
        group.advance(59);
        assertDraining(group.health());
        group.advance(1);
        assertTrue(group.health().isEmpty());
        TargetHealth left = group.targetHealth().getFirst();
        assertEquals("unused", left.getState());
        assertEquals("Target.NotRegistered", left.getReason());
    }

    @Test
    void theEndOfTheDelayClosesWhatIsStillOpenToTheTarget() {
        DrainingGroup group = drainingGroup("60");
        ElbV2TargetDrains.Connection finished = group.timers().drains.open(group.arn(), group.target(), group.group());
        finished.closeWith(group.closed()::incrementAndGet);
        finished.done();

        group.deregister();
        group.advance(59);
        assertEquals(0, group.closed().get());
        group.advance(1);

        assertEquals(1, group.closed().get());
    }

    @Test
    void registeringADrainingTargetRegistersItAgainAndKeepsWhatIsOpenToIt() {
        DrainingGroup group = drainingGroup("60").deregister();
        group.advance(30);

        service.registerTargets(REGION, group.arn(), List.of(target("i-draining", null)));
        group.advance(60);

        assertEquals(0, group.closed().get());
        assertEquals(List.of(9999), group.group().getTargets().stream().map(TargetDescription::getPort).toList());
        assertTrue(group.group().getDrainingTargets().isEmpty());
        verify(healthChecker, times(2)).addTargets(eq(group.arn()), anyList(), eq(group.group()));
    }

    @Test
    void deregisteringADrainingTargetAgainKeepsItsDelay() {
        DrainingGroup group = drainingGroup("60").deregister();
        group.advance(30);

        group.deregister();
        assertDraining(group.health());
        group.advance(30);

        assertTrue(group.health().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "soon"})
    void withoutADelayATargetLeavesAtOnceAndWhatIsOpenToItCloses(String delay) {
        DrainingGroup group = drainingGroupWithStoredDelay(createTargetGroup("draining-tg"), delay).deregister();

        assertEquals(Boolean.FALSE, group.targetRegisteredWhenClosed().get());
        assertTrue(group.health().isEmpty());
        assertEquals(1, group.closed().get());
        assertEquals(0, group.timers().pending());
    }

    @Test
    void aDelayAboveAnHourDrainsForAnHour() {
        DrainingGroup group = drainingGroupWithStoredDelay(createTargetGroup("draining-tg"), "86400").deregister();

        group.advance(3599);
        assertDraining(group.health());
        group.advance(1);

        assertTrue(group.health().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "HTTP, false, true",
            "TCP, , false",
            "TCP, true, true",
            "UDP, , true",
            "UDP, false, false"
    })
    void onlyANetworkTargetGroupWithoutConnectionTerminationLeavesConnectionsOpen(String protocol, String termination,
                                                                                  boolean closes) {
        String arn = healthCheckedGroup("drain-" + protocol.toLowerCase(), protocol, "instance", null, null, null)
                .getTargetGroupArn();
        if (termination != null) {
            service.modifyTargetGroupAttributes(REGION, arn,
                    Map.of("deregistration_delay.connection_termination.enabled", termination));
        }

        DrainingGroup group = drainingGroup(arn, "10").deregister();
        assertEquals(0, group.closed().get());
        group.advance(10);

        assertEquals(closes ? 1 : 0, group.closed().get());
        assertTrue(group.health().isEmpty());
    }

    @Test
    void deletingTheGroupEndsTheDrainsOfItsTargets() {
        DrainingGroup group = drainingGroup("60").deregister();
        assertEquals(0, group.closed().get());

        service.deleteTargetGroup(REGION, group.arn());

        assertEquals(1, group.closed().get());
    }

    @Test
    void deletingTheGroupClosesWhatIsOpenToItsRegisteredTargetsAndRefusesNewRequests() {
        DrainingGroup group = drainingGroup(createTargetGroup("deleted-with-open-connection"), "60");

        service.deleteTargetGroup(REGION, group.arn());

        assertEquals(1, group.closed().get());
        assertEquals(Boolean.FALSE, group.targetRegisteredWhenClosed().get());
        assertTrue(group.group().getTargets().isEmpty());
        assertNull(group.timers().drains.open(group.arn(), group.target(), group.group()));
    }

    @Test
    void aLambdaTargetLeavesAtOnce() {
        ElbV2DrainTimers timers = drainTimers(service);
        String arn = lambdaGroup("lambda-drain", null, null).getTargetGroupArn();
        // Floci stores the attribute, which AWS refuses for a Lambda target group; a Lambda target still never drains.
        setDeregistrationDelay(service, arn, "60");
        String function = "arn:aws:lambda:us-west-2:000000000000:function:target";
        service.registerTargets(REGION, arn, List.of(target(function, null)));

        service.deregisterTargets(REGION, arn, List.of(target(function, null)));

        assertTrue(service.describeTargetHealth(REGION, arn, null).isEmpty());
        assertEquals(0, timers.pending());
    }

    @Test
    void aRestartTimesTheDrainsAgainAndEndsTheOnesThatRanOutMeanwhile(@TempDir Path dir) {
        ElbV2Service first = persistentService(dir);
        ElbV2DrainTimers timers = drainTimers(first);
        String arn = createTargetGroup(first, "restarted-drains");
        setDeregistrationDelay(first, arn, "60");
        first.registerTargets(REGION, arn, List.of(target("i-early", 9999), target("i-late", 9999)));
        first.deregisterTargets(REGION, arn, List.of(target("i-early", 9999)));
        timers.clock.advance(Duration.ofSeconds(30));
        first.deregisterTargets(REGION, arn, List.of(target("i-late", 9999)));
        timers.stop();
        timers.clock.advance(Duration.ofSeconds(40));

        ElbV2Service restarted = persistentService(dir);
        restarted.drains = timers.drains;
        restarted.restorePersistedRuntime();

        List<TargetHealth> health = restarted.describeTargetHealth(REGION, arn, null);
        assertEquals(List.of("i-late"), health.stream().map(target -> target.getTarget().getId()).toList());
        assertEquals("draining", health.getFirst().getState());
        timers.advance(Duration.ofSeconds(19));
        assertEquals(1, restarted.describeTargetHealth(REGION, arn, null).size());
        timers.advance(Duration.ofSeconds(1));
        assertTrue(restarted.describeTargetHealth(REGION, arn, null).isEmpty());
        assertTrue(persistentService(dir).getTargetGroup(REGION, arn).getDrainingTargets().isEmpty());
    }

    @Test
    void aDrainStoredWithoutItsEndEndsAtTheRestart(@TempDir Path dir) {
        ElbV2Service first = persistentService(dir);
        String arn = createTargetGroup(first, "damaged-drain");
        first.getTargetGroup(REGION, arn)
                .setDrainingTargets(List.of(new DrainingTarget(target("i-damaged", 9999), null)));
        setDeregistrationDelay(first, arn, "60");

        ElbV2Service restarted = persistentService(dir);
        drainTimers(restarted);
        restarted.restorePersistedRuntime();

        assertTrue(restarted.describeTargetHealth(REGION, arn, null).isEmpty());
    }

    /**
     * A target group whose targets drain for its {@code deregistration_delay.timeout_seconds} on a clock the test
     * moves, with {@code target} registered and one connection open to it, which counts in {@code closed} how often
     * the load balancer closes it.
     */
    private record DrainingGroup(ElbV2Service service, ElbV2DrainTimers timers, String arn, TargetGroup group,
                                 TargetDescription target, AtomicInteger closed,
                                 AtomicReference<Boolean> targetRegisteredWhenClosed) {

        DrainingGroup deregister() {
            service.deregisterTargets(REGION, arn, List.of(target));
            return this;
        }

        void advance(long seconds) {
            timers.advance(Duration.ofSeconds(seconds));
        }

        List<TargetHealth> health() {
            return service.describeTargetHealth(REGION, arn, null);
        }

        /** DescribeTargetHealth for {@code target} alone, named in the request. */
        List<TargetHealth> targetHealth() {
            return service.describeTargetHealth(REGION, arn, List.of(target));
        }
    }

    private DrainingGroup drainingGroup(String delaySeconds) {
        return drainingGroup(createTargetGroup("draining-tg"), delaySeconds);
    }

    private DrainingGroup drainingGroup(String arn, String delaySeconds) {
        setDeregistrationDelay(service, arn, delaySeconds);
        return openDrainingGroup(arn);
    }

    /** A group whose stored delay bypasses validation, as one an earlier version saved could hold. */
    private DrainingGroup drainingGroupWithStoredDelay(String arn, String delaySeconds) {
        service.getTargetGroup(REGION, arn).getAttributes()
                .put("deregistration_delay.timeout_seconds", delaySeconds);
        return openDrainingGroup(arn);
    }

    /**
     * A group with {@code i-draining} registered and one connection open to it, which counts in {@code closed} how
     * often the load balancer closes it and records in {@code targetRegisteredWhenClosed} whether the group still
     * listed the target then.
     */
    private DrainingGroup openDrainingGroup(String arn) {
        ElbV2DrainTimers timers = drainTimers(service);
        TargetDescription target = target("i-draining", 9999);
        service.registerTargets(REGION, arn, List.of(target));
        TargetGroup group = service.getTargetGroup(REGION, arn);
        AtomicInteger closed = new AtomicInteger();
        AtomicReference<Boolean> targetRegisteredWhenClosed = new AtomicReference<>();
        timers.drains.open(arn, target, group).closeWith(() -> {
            closed.incrementAndGet();
            targetRegisteredWhenClosed.set(!group.getTargets().isEmpty());
        });
        return new DrainingGroup(service, timers, arn, group, target, closed, targetRegisteredWhenClosed);
    }

    /** Drains on a clock the test moves, for the targets {@code on} deregisters. */
    private static ElbV2DrainTimers drainTimers(ElbV2Service on) {
        ElbV2DrainTimers timers = new ElbV2DrainTimers();
        on.drains = timers.drains;
        return timers;
    }

    private static void setDeregistrationDelay(ElbV2Service on, String arn, String delaySeconds) {
        on.modifyTargetGroupAttributes(REGION, arn, Map.of("deregistration_delay.timeout_seconds", delaySeconds));
    }

    private static void assertDraining(List<TargetHealth> health) {
        assertEquals(1, health.size());
        TargetHealth draining = health.getFirst();
        assertEquals("i-draining", draining.getTarget().getId());
        assertEquals("9999", draining.getHealthCheckPort());
        assertEquals("draining", draining.getState());
        assertEquals("Target.DeregistrationInProgress", draining.getReason());
        assertEquals("Target deregistration is in progress", draining.getDescription());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 65536, Integer.MAX_VALUE})
    void createTargetGroupRejectsOutOfRangePortBeforePublishing(int port) {
        AwsException error = assertThrows(AwsException.class, () -> service.createTargetGroup(
                REGION, "invalid-port", "HTTP", "HTTP1", port, "vpc-a", "ip",
                "HTTP", "traffic-port", true, "/", 30, 5, 5, 2, "200", "ipv4", Map.of()));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(service.describeTargetGroups(REGION, null, null, null).isEmpty());
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @CsvSource({"register,0", "register,65536", "deregister,0", "deregister,65536", "health,0", "health,65536"})
    void targetPortValidationPrecedesLookup(String operation, int port) {
        AwsException error = assertThrows(AwsException.class,
                () -> targetOperation(operation, "missing-group", List.of(target("i-valid", port))));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("targets.1.member.port"));
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @ValueSource(strings = {"register", "deregister", "health"})
    void invalidTargetPortInBatchPreservesRegisteredTargets(String operation) {
        String arn = createTargetGroup("range-batch");
        service.registerTargets(REGION, arn, List.of(target("i-valid", 9999)));
        clearInvocations(healthChecker);
        AwsException error = assertThrows(AwsException.class, () -> targetOperation(operation, arn,
                List.of(target("i-valid", null), target("i-invalid", 65536))));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("targets.2.member.port"));
        List<TargetDescription> registered = service.describeTargetGroups(REGION, null, List.of(arn), null)
                .getFirst().getTargets();
        assertEquals(1, registered.size());
        assertEquals("i-valid", registered.getFirst().getId());
        assertEquals(9999, registered.getFirst().getPort());
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @CsvSource({"register,65536,65537", "deregister,65536,65537", "health,65536,65537",
            "register,65537,65536", "deregister,65537,65536", "health,65537,65536"})
    void targetPortErrorsAggregateBeforeMutation(String operation, int first, int second) {
        String arn = createTargetGroup("aggregate-ports");
        service.registerTargets(REGION, arn, List.of(target("i-valid", 9999)));
        clearInvocations(healthChecker);
        AwsException error = assertThrows(AwsException.class, () -> targetOperation(operation, arn,
                List.of(target("i-valid", null), target("i-first", first), target("i-second", second))));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("2 validation errors detected: Value '" + first
                + "' at 'targets.2.member.port' failed to satisfy constraint: Member must have value "
                + "less than or equal to 65535; Value '" + second
                + "' at 'targets.3.member.port' failed to satisfy constraint: Member must have value "
                + "less than or equal to 65535", error.getMessage());
        List<TargetDescription> registered = service.describeTargetGroups(REGION, null, List.of(arn), null)
                .getFirst().getTargets();
        assertEquals(1, registered.size());
        assertEquals("i-valid", registered.getFirst().getId());
        assertEquals(9999, registered.getFirst().getPort());
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 65535})
    void targetPortBoundariesRemainUsable(int port) {
        TargetGroup group = service.createTargetGroup(REGION, "boundary-port", "HTTP", "HTTP1", port,
                "vpc-a", "ip", "HTTP", "traffic-port", true, "/", 30, 5, 5, 2, "200", "ipv4", Map.of());
        String arn = group.getTargetGroupArn();
        service.registerTargets(REGION, arn, List.of(target("10.0.0.5", null), target("10.0.0.5", port)));
        assertEquals(1, group.getTargets().size());
        assertEquals(port, group.getTargets().getFirst().getPort());
        service.deregisterTargets(REGION, arn, List.of(target("10.0.0.5", null)));
        assertTrue(group.getTargets().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"register,1", "register,65535", "deregister,1", "deregister,65535", "health,1", "health,65535"})
    void lambdaTargetPortsAreRejectedBeforeBatchMutation(String operation, int port) {
        TargetGroup group = lambdaGroup("lambda-port", null, false);
        String id = "arn:aws:lambda:us-west-2:000000000000:function:target";
        service.registerTargets(REGION, group.getTargetGroupArn(), List.of(target(id, null)));
        clearInvocations(healthChecker);
        AwsException error = assertThrows(AwsException.class, () -> targetOperation(operation,
                group.getTargetGroupArn(), List.of(target(id, null), target(id, port))));
        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Port cannot be specified for Lambda function targets", error.getMessage());
        assertEquals(1, group.getTargets().size());
        assertEquals(null, group.getTargets().getFirst().getPort());
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @ValueSource(strings = {"register", "deregister", "health"})
    void lambdaTargetPortRangeValidationPrecedesTargetTypeValidation(String operation) {
        TargetGroup group = lambdaGroup("lambda-range", null, false);
        clearInvocations(healthChecker);
        AwsException error = assertThrows(AwsException.class, () -> targetOperation(operation,
                group.getTargetGroupArn(), List.of(target("lambda-target", 65536))));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("targets.1.member.port"));
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 65535})
    void lambdaTargetsDoNotInheritGroupPort(int port) {
        TargetGroup group = lambdaGroup("lambda-group-port", port, false);
        String arn = group.getTargetGroupArn();
        String id = "arn:aws:lambda:us-west-2:000000000000:function:target";
        service.registerTargets(REGION, arn, List.of(target(id, null)));
        TargetDescription described = service.describeTargetHealth(REGION, arn, null).getFirst().getTarget();
        assertNull(described.getPort());
        service.deregisterTargets(REGION, arn, List.of(described));
        assertTrue(service.describeTargetHealth(REGION, arn, null).isEmpty());
    }

    @Test
    void lambdaHealthChecksDefaultDisabledAndDescribeUnavailable() {
        TargetGroup group = lambdaGroup("lambda-disabled", null, null);
        assertFalse(group.getHealthCheckEnabled());
        service.registerTargets(REGION, group.getTargetGroupArn(), List.of(target("function", null)));
        TargetHealth health = service.describeTargetHealth(REGION, group.getTargetGroupArn(), null).getFirst();
        assertEquals("unavailable", health.getState());
        assertEquals("Target.HealthCheckDisabled", health.getReason());
        assertEquals("N/A", health.getHealthCheckPort());
    }

    @Test
    void lambdaHealthChecksCanBeDisabledAfterExplicitEnablement() {
        TargetGroup group = lambdaGroup("lambda-toggle", null, true);
        assertTrue(group.getHealthCheckEnabled());
        service.registerTargets(REGION, group.getTargetGroupArn(), List.of(target("function", null)));
        service.modifyTargetGroup(REGION, group.getTargetGroupArn(), null, null, false,
                null, null, null, null, null, null);
        TargetHealth health = service.describeTargetHealth(REGION, group.getTargetGroupArn(), null).getFirst();
        assertEquals("unavailable", health.getState());
        assertEquals("Target.HealthCheckDisabled", health.getReason());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"instance", "ip", "alb"})
    void nonLambdaHealthChecksCannotBeDisabledAtCreate(String targetType) {
        AwsException error = assertThrows(AwsException.class, () -> service.createTargetGroup(
                REGION, "network-disabled", "HTTP", "HTTP1", 80, "vpc-a", targetType,
                "HTTP", "traffic-port", false, "/", 30, 5, 5, 2, "200", "ipv4", Map.of()));
        assertEquals("InvalidConfigurationRequest", error.getErrorCode());
        assertEquals("Health check enabled must be true for target groups with target type '"
                + (targetType == null ? "instance" : targetType) + "'", error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeTargetGroups(REGION, null, null, null).isEmpty());
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @ValueSource(strings = {"instance", "ip", "alb"})
    void nonLambdaDisableRejectsAllChangesBeforeMutation(String targetType) {
        TargetGroup group = service.createTargetGroup(REGION, "network-enabled", "HTTP", "HTTP1", 80,
                "vpc-a", targetType, "HTTP", "traffic-port", null, "/", 30, 5, 5, 2,
                "200", "ipv4", Map.of());
        assertTrue(group.getHealthCheckEnabled());
        clearInvocations(healthChecker);
        AwsException error = assertThrows(AwsException.class, () -> service.modifyTargetGroup(
                REGION, group.getTargetGroupArn(), "HTTPS", "443", false, "/changed", 60, 10, 3, 4, "204"));
        assertEquals("InvalidConfigurationRequest", error.getErrorCode());
        assertEquals("Health check enabled must be true for target groups with target type '"
                + (targetType == null ? "instance" : targetType) + "'", error.getMessage());
        assertEquals(400, error.getHttpStatus());
        assertTrue(group.getHealthCheckEnabled());
        assertEquals("HTTP", group.getHealthCheckProtocol());
        assertEquals("traffic-port", group.getHealthCheckPort());
        assertEquals("/", group.getHealthCheckPath());
        assertEquals(30, group.getHealthCheckIntervalSeconds());
        assertEquals(5, group.getHealthCheckTimeoutSeconds());
        assertEquals("200", group.getMatcher());
        verifyNoInteractions(healthChecker);
    }

    private void targetOperation(String operation, String arn, List<TargetDescription> targets) {
        Runnable request = switch (operation) {
            case "register" -> () -> service.registerTargets(REGION, arn, targets);
            case "deregister" -> () -> service.deregisterTargets(REGION, arn, targets);
            case "health" -> () -> service.describeTargetHealth(REGION, arn, targets);
            default -> throw new IllegalArgumentException(operation);
        };
        request.run();
    }

    static TargetDescription target(String id, Integer port) {
        TargetDescription target = new TargetDescription();
        target.setId(id);
        target.setPort(port);
        return target;
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1, 121, Integer.MAX_VALUE})
    void createRejectsInvalidHealthTimeoutBeforePublishing(int timeout) {
        AwsException error = assertThrows(AwsException.class, () -> service.createTargetGroup(
                REGION, "invalid-timeout", "HTTP", "HTTP1", 80, "vpc-a", "ip",
                "HTTP", "traffic-port", true, "/", 30, timeout, 5, 2, "200", "ipv4", Map.of()));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("healthCheckTimeoutSeconds"));
        assertTrue(service.describeTargetGroups(REGION, null, null, null).isEmpty());
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1, 121, Integer.MAX_VALUE})
    void modifyRejectsInvalidHealthTimeoutBeforeAnyMutation(int timeout) {
        String arn = createTargetGroup("timeout-state");
        AwsException error = assertThrows(AwsException.class, () -> service.modifyTargetGroup(
                REGION, arn, "HTTPS", "443", false, "/changed", 60, timeout, 3, 4, "204"));
        assertEquals("ValidationError", error.getErrorCode());
        TargetGroup group = service.describeTargetGroups(REGION, null, List.of(arn), null).getFirst();
        assertEquals("HTTP", group.getHealthCheckProtocol());
        assertEquals("traffic-port", group.getHealthCheckPort());
        assertTrue(group.getHealthCheckEnabled());
        assertEquals("/v1/ready", group.getHealthCheckPath());
        assertEquals(30, group.getHealthCheckIntervalSeconds());
        assertEquals(5, group.getHealthCheckTimeoutSeconds());
        assertEquals(5, group.getHealthyThresholdCount());
        assertEquals(2, group.getUnhealthyThresholdCount());
        assertEquals("200", group.getMatcher());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 4, 301, Integer.MAX_VALUE})
    void createRejectsInvalidHealthIntervalBeforePublishing(int interval) {
        AwsException error = assertThrows(AwsException.class, () -> service.createTargetGroup(
                REGION, "invalid-interval", "HTTP", "HTTP1", 80, "vpc-a", "ip",
                "HTTP", "traffic-port", true, "/", interval, 5, 5, 2, "200", "ipv4", Map.of()));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("healthCheckIntervalSeconds"));
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.describeTargetGroups(REGION, null, null, null).isEmpty());
        verifyNoInteractions(healthChecker);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 4, 301, Integer.MAX_VALUE})
    void modifyRejectsInvalidHealthIntervalBeforeAnyMutation(int interval) {
        String arn = createTargetGroup("interval-state");
        TargetGroup group = service.describeTargetGroups(REGION, null, List.of(arn), null).getFirst();
        clearInvocations(healthChecker, dataPlane);

        AwsException error = assertThrows(AwsException.class, () -> service.modifyTargetGroup(
                REGION, arn, "HTTPS", "443", false, "/changed", interval, 10, 3, 4, "204"));

        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("healthCheckIntervalSeconds"));
        assertEquals(400, error.getHttpStatus());
        assertEquals("HTTP", group.getHealthCheckProtocol());
        assertEquals("traffic-port", group.getHealthCheckPort());
        assertTrue(group.getHealthCheckEnabled());
        assertEquals("/v1/ready", group.getHealthCheckPath());
        assertEquals(30, group.getHealthCheckIntervalSeconds());
        assertEquals(5, group.getHealthCheckTimeoutSeconds());
        assertEquals(5, group.getHealthyThresholdCount());
        assertEquals(2, group.getUnhealthyThresholdCount());
        assertEquals("200", group.getMatcher());
        verifyNoInteractions(healthChecker, dataPlane);
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 300})
    void healthIntervalBoundariesAndOmittedUpdateRemainValid(int interval) {
        TargetGroup group = service.createTargetGroup(REGION, "interval-boundary", "HTTP", "HTTP1", 80,
                "vpc-a", "ip", "HTTP", "traffic-port", true, "/", interval, 5, 5, 2,
                "200", "ipv4", Map.of());
        assertEquals(interval, group.getHealthCheckIntervalSeconds());
        service.modifyTargetGroup(REGION, group.getTargetGroupArn(), null, null, null,
                "/changed", null, null, null, null, null);
        assertEquals(interval, group.getHealthCheckIntervalSeconds());
        service.modifyTargetGroup(REGION, group.getTargetGroupArn(), null, null, null,
                null, interval == 5 ? 300 : 5, null, null, null, null);
        assertEquals(interval == 5 ? 300 : 5, group.getHealthCheckIntervalSeconds());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 120})
    void healthTimeoutBoundariesAndOmittedUpdateRemainValid(int timeout) {
        TargetGroup group = service.createTargetGroup(REGION, "timeout-boundary", "HTTP", "HTTP1", 80,
                "vpc-a", "ip", "HTTP", "traffic-port", true, "/", 30, timeout, 5, 2,
                "200", "ipv4", Map.of());
        assertEquals(timeout, group.getHealthCheckTimeoutSeconds());
        service.modifyTargetGroup(REGION, group.getTargetGroupArn(), null, null, null,
                "/changed", null, null, null, null, null);
        assertEquals(timeout, group.getHealthCheckTimeoutSeconds());
        service.modifyTargetGroup(REGION, group.getTargetGroupArn(), null, null, null,
                null, null, timeout == 2 ? 120 : 2, null, null, null);
        assertEquals(timeout == 2 ? 120 : 2, group.getHealthCheckTimeoutSeconds());
    }

    /**
     * "For Application Load Balancers, the default is HTTP. For Network Load Balancers and Gateway Load Balancers,
     * the default is TCP", and a target type of alb supports only HTTP and HTTPS checks. A TCP check has no path or
     * matcher.
     */
    @ParameterizedTest
    @CsvSource({"HTTP, instance, HTTP", "HTTPS, ip, HTTP", "TCP, instance, TCP", "TLS, ip, TCP", "UDP, instance, TCP",
            "TCP_UDP, ip, TCP", "GENEVE, ip, TCP", "TCP, alb, HTTP"})
    void theHealthCheckProtocolDefaultsByTheTargetGroupProtocol(String protocol, String targetType, String expected) {
        TargetGroup group = healthCheckedGroup("defaults-" + protocol.toLowerCase().replace('_', '-') + "-" + targetType,
                protocol, targetType, null, null, null);

        assertEquals(expected, group.getHealthCheckProtocol());
        assertEquals("HTTP".equals(expected) ? "/" : null, group.getHealthCheckPath());
        assertEquals("HTTP".equals(expected) ? "200" : null, group.getMatcher());
    }

    /**
     * A health check uses HTTP, HTTPS or TCP, and TCP is not supported for an HTTP or HTTPS target group or a target
     * type of alb. The refusal names the protocols the target group takes, as AWS's does for a TCP check of an HTTP
     * target group, on create and on modify alike: "Health check protocol 'TCP' must be one of 'HTTP, HTTPS'".
     */
    @ParameterizedTest
    @CsvSource({"HTTP, instance, TCP, 'HTTP, HTTPS'", "HTTPS, ip, TCP, 'HTTP, HTTPS'", "TCP, alb, TCP, 'HTTP, HTTPS'",
            "HTTP, ip, TLS, 'HTTP, HTTPS'", "TCP, ip, TLS, 'HTTP, HTTPS, TCP'", "TCP, ip, UDP, 'HTTP, HTTPS, TCP'",
            "UDP, ip, TCP_UDP, 'HTTP, HTTPS, TCP'", "TCP, ip, GENEVE, 'HTTP, HTTPS, TCP'",
            "TCP, ip, QUIC, 'HTTP, HTTPS, TCP'", "TCP_UDP, ip, TCP_QUIC, 'HTTP, HTTPS, TCP'"})
    void aHealthCheckProtocolTheTargetGroupDoesNotTakeIsRefused(String protocol, String targetType,
                                                               String healthCheckProtocol, String supported) {
        String message = "Health check protocol '" + healthCheckProtocol + "' must be one of '" + supported + "'";
        assertRefused("ValidationError", message,
                () -> healthCheckedGroup("refused", protocol, targetType, healthCheckProtocol, null, null));
        assertTrue(service.describeTargetGroups(REGION, null, null, null).isEmpty());

        TargetGroup created = healthCheckedGroup("kept", protocol, targetType, null, null, null);
        String arn = created.getTargetGroupArn();
        String checkProtocol = created.getHealthCheckProtocol();
        assertRefused("ValidationError", message, () -> service.modifyTargetGroup(REGION, arn, healthCheckProtocol,
                "8080", null, null, null, null, null, null, null));
        assertEquals(checkProtocol, storedGroup(arn).getHealthCheckProtocol());
        assertEquals("traffic-port", storedGroup(arn).getHealthCheckPort());
    }

    /**
     * {@code HealthCheckPath} and {@code Matcher} are "[HTTP/HTTPS health checks]" members, judged against the check
     * the request leaves: the protocol it names, the default, or the one the target group has.
     */
    @Test
    void aTcpCheckCarriesNoPathOrMatcher() {
        String paths = "Health check paths are not supported for TCP health checks";
        String matchers = "Health check matchers are not supported for TCP health checks";
        assertRefused("InvalidConfigurationRequest", paths,
                () -> healthCheckedGroup("named-tcp", "TCP", "ip", "TCP", "/health", null));
        assertRefused("InvalidConfigurationRequest", paths,
                () -> healthCheckedGroup("default-tcp", "TLS", "ip", null, "/health", null));
        assertRefused("InvalidConfigurationRequest", matchers,
                () -> healthCheckedGroup("default-tcp", "TCP", "ip", null, null, "200-399"));
        assertTrue(service.describeTargetGroups(REGION, null, null, null).isEmpty());

        String tcp = healthCheckedGroup("tcp", "TCP", "ip", null, null, null).getTargetGroupArn();
        assertRefused("InvalidConfigurationRequest", paths, () -> service.modifyTargetGroup(REGION, tcp, null, "8080",
                null, "/health", null, null, null, null, null));
        assertEquals("traffic-port", storedGroup(tcp).getHealthCheckPort());
        String http = healthCheckedGroup("http", "TCP", "ip", "HTTP", "/ready", "200-399").getTargetGroupArn();
        assertRefused("InvalidConfigurationRequest", matchers, () -> service.modifyTargetGroup(REGION, http, "TCP",
                null, null, null, null, null, null, null, "200"));
        assertEquals("HTTP", storedGroup(http).getHealthCheckProtocol());
        assertEquals("/ready", storedGroup(http).getHealthCheckPath());
        assertEquals("200-399", storedGroup(http).getMatcher());
    }

    /**
     * Moving a TCP check to HTTP or HTTPS takes both a path and a matcher: the modify fills in neither. A check that
     * is HTTP or HTTPS already keeps its own, and one moved to TCP drops them.
     */
    @Test
    void movingATcpCheckToHttpTakesAPathAndAMatcher() {
        String arn = healthCheckedGroup("to-http", "TCP", "ip", null, null, null).getTargetGroupArn();
        for (String[] members : new String[][]{{null, null}, {"/ready", null}, {null, "200-399"}}) {
            assertRefused("ValidationError", "Path and return code are required for layer 7 health checks.",
                    () -> service.modifyTargetGroup(REGION, arn, "HTTP", "8080", null, members[0], null, null, null,
                            null, members[1]));
            assertEquals("TCP", storedGroup(arn).getHealthCheckProtocol());
            assertEquals("traffic-port", storedGroup(arn).getHealthCheckPort());
            assertNull(storedGroup(arn).getHealthCheckPath());
        }

        service.modifyTargetGroup(REGION, arn, "HTTPS", "8443", null, "/ready", null, null, null, null, "200-399");
        assertEquals("HTTPS", storedGroup(arn).getHealthCheckProtocol());
        assertEquals("/ready", storedGroup(arn).getHealthCheckPath());
        assertEquals("200-399", storedGroup(arn).getMatcher());

        service.modifyTargetGroup(REGION, arn, "HTTP", null, null, null, null, null, null, null, null);
        assertEquals("HTTP", storedGroup(arn).getHealthCheckProtocol());
        assertEquals("/ready", storedGroup(arn).getHealthCheckPath());
        assertEquals("200-399", storedGroup(arn).getMatcher());

        service.modifyTargetGroup(REGION, arn, "TCP", null, null, null, null, null, null, null, null);
        assertEquals("TCP", storedGroup(arn).getHealthCheckProtocol());
        assertNull(storedGroup(arn).getHealthCheckPath());
        assertNull(storedGroup(arn).getMatcher());
    }

    /**
     * A rollback puts back the health check it saved. A TCP check saved before TCP checks dropped their path and
     * matcher still holds them, and they are not put back.
     */
    @Test
    void aRestoredTcpCheckGetsNoPathOrMatcher() {
        String arn = healthCheckedGroup("restored", "TCP", "ip", "HTTP", "/ready", "200-399").getTargetGroupArn();
        TargetGroup saved = new TargetGroup();
        saved.setHealthCheckProtocol("TCP");
        saved.setHealthCheckPort("traffic-port");
        saved.setHealthCheckEnabled(true);
        saved.setHealthCheckPath("/");
        saved.setHealthCheckIntervalSeconds(10);
        saved.setHealthCheckTimeoutSeconds(6);
        saved.setHealthyThresholdCount(3);
        saved.setUnhealthyThresholdCount(4);
        saved.setMatcher("200");

        service.restoreHealthCheck(REGION, arn, saved);

        TargetGroup restored = storedGroup(arn);
        assertEquals("TCP", restored.getHealthCheckProtocol());
        assertNull(restored.getHealthCheckPath());
        assertNull(restored.getMatcher());
        assertEquals(10, restored.getHealthCheckIntervalSeconds());
        assertEquals(6, restored.getHealthCheckTimeoutSeconds());
        assertEquals(3, restored.getHealthyThresholdCount());
        assertEquals(4, restored.getUnhealthyThresholdCount());

        saved.setHealthCheckProtocol("HTTPS");
        saved.setHealthCheckPath("/live");
        saved.setMatcher("204");
        service.restoreHealthCheck(REGION, arn, saved);

        assertEquals("HTTPS", storedGroup(arn).getHealthCheckProtocol());
        assertEquals("/live", storedGroup(arn).getHealthCheckPath());
        assertEquals("204", storedGroup(arn).getMatcher());
    }

    @Test
    void restoreReplaysIntervalSavedBeforeRangeWasValidated() {
        String arn = healthCheckedGroup("legacy-interval", "HTTP", "instance", "HTTP", "/", "200").getTargetGroupArn();
        TargetGroup saved = new TargetGroup();
        saved.setHealthCheckProtocol("HTTP");
        saved.setHealthCheckPort("traffic-port");
        saved.setHealthCheckEnabled(true);
        saved.setHealthCheckPath("/");
        saved.setHealthCheckIntervalSeconds(1);
        saved.setHealthCheckTimeoutSeconds(6);
        saved.setHealthyThresholdCount(3);
        saved.setUnhealthyThresholdCount(4);
        saved.setMatcher("200");

        service.restoreHealthCheck(REGION, arn, saved);

        assertEquals(1, storedGroup(arn).getHealthCheckIntervalSeconds());
    }

    @Test
    void http2SwitchMustBeTrueOrFalse() {
        String lb = service.createLoadBalancer(REGION, "http2-switch", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        service.modifyLoadBalancerAttributes(REGION, lb, Map.of("routing.http2.enabled", "false"));

        assertRefused("ValidationError",
                "The value of 'routing.http2.enabled' must be 'true' or 'false', but was 'flase'",
                () -> service.modifyLoadBalancerAttributes(REGION, lb,
                        Map.of("routing.http2.enabled", "flase", "idle_timeout.timeout_seconds", "90")));

        assertEquals(Map.of("routing.http2.enabled", "false"),
                service.getLoadBalancer(REGION, lb).getAttributes());
    }

    @Test
    void anHttpsListenerWhoseRuleForwardsToAGrpcGroupCannotBecomeHttp() {
        String http1 = createTargetGroup("downgrade-default");
        Listener listener = createHttpsListener("downgrade", http1);
        Rule rule = service.createRule(REGION, listener.getListenerArn(), List.of(pathPattern("/grpc/*")), 10,
                List.of(forwardAction(createGrpcTargetGroup("downgrade-rule"))), Map.of());

        assertHttpRefused(() -> service.modifyListener(REGION, listener.getListenerArn(), "HTTP", 8080, null, null,
                List.of(forwardAction(createTargetGroup("downgrade-other"))), null));

        assertEquals("HTTPS", listener.getProtocol());
        assertEquals(9443, listener.getPort());
        assertEquals(List.of(HELD_CERTIFICATE), listener.servedCertificates());
        assertEquals(http1, listener.getDefaultActions().getFirst().getTargetGroupArn());
        service.deleteRule(REGION, rule.getRuleArn());
        assertEquals("HTTP", service.modifyListener(REGION, listener.getListenerArn(), "HTTP", null, null, null,
                null, null).getProtocol());
    }

    @Test
    void anHttpsListenerWhoseDefaultActionForwardsToAGrpcGroupCannotBecomeHttpUnlessItIsReplaced() {
        Listener listener = createHttpsListener("downgrade-default-action", createGrpcTargetGroup("grpc-default"));
        String http1 = createTargetGroup("http1-default");

        assertHttpRefused(() -> service.modifyListener(REGION, listener.getListenerArn(), "HTTP", null, null, null,
                null, null));
        assertEquals("HTTPS", listener.getProtocol());

        service.modifyListener(REGION, listener.getListenerArn(), "HTTP", null, null, null,
                List.of(forwardAction(http1)), null);
        assertEquals("HTTP", listener.getProtocol());
    }

    @Test
    void aRefusedRuleChangeOnAnHttpListenerChangesNothing() {
        String http1 = createTargetGroup("rule-refusal");
        String grpc = createGrpcTargetGroup("rule-refusal-grpc");
        String listener = createListener("rule-refusal", http1);
        Rule rule = service.createRule(REGION, listener, List.of(pathPattern("/a/*")), 10,
                List.of(forwardAction(http1)), Map.of());

        assertHttpRefused(() -> service.modifyRule(REGION, rule.getRuleArn(), List.of(pathPattern("/b/*")),
                List.of(forwardAction(grpc))));
        assertHttpRefused(() -> service.createRule(REGION, listener, List.of(pathPattern("/c/*")), 20,
                List.of(forwardAction(grpc)), Map.of()));

        assertEquals(List.of("/a/*"), rule.getConditions().getFirst().getPathPatternValues());
        assertEquals(http1, rule.getActions().getFirst().getTargetGroupArn());
        assertEquals(2, service.describeRules(REGION, listener, null).size());
        assertEquals(List.of(), loadBalancersOf(grpc));
    }

    /** The change the load balancer takes first decides, whichever call checked its request first. */
    @ParameterizedTest
    @ValueSource(strings = {"create", "modify"})
    void aRuleChangeThatWaitedForADowngradeToHttpSeesIt(String change) throws Exception {
        String http1 = createTargetGroup("race-" + change);
        String grpc = createGrpcTargetGroup("race-grpc-" + change);
        Listener listener = createHttpsListener("race-" + change, http1);
        String arn = listener.getListenerArn();
        Rule rule = service.createRule(REGION, arn, List.of(pathPattern("/a/*")), 10,
                List.of(forwardAction(http1)), Map.of());

        assertWaitsFor(service.getLoadBalancer(REGION, listener.getLoadBalancerArn()), () -> assertHttpRefused(() -> {
            if ("create".equals(change)) {
                service.createRule(REGION, arn, List.of(pathPattern("/b/*")), 20, List.of(forwardAction(grpc)),
                        Map.of());
            } else {
                service.modifyRule(REGION, rule.getRuleArn(), null, List.of(forwardAction(grpc)));
            }
        }), () -> service.modifyListener(REGION, arn, "HTTP", null, null, null, null, null));

        assertEquals("HTTP", listener.getProtocol());
        assertEquals(List.of(), loadBalancersOf(grpc));
    }

    @Test
    void aDowngradeToHttpThatWaitedForARuleChangeSeesIt() throws Exception {
        String grpc = createGrpcTargetGroup("race-downgrade-grpc");
        Listener listener = createHttpsListener("race-downgrade", createTargetGroup("race-downgrade"));
        String arn = listener.getListenerArn();

        assertWaitsFor(service.getLoadBalancer(REGION, listener.getLoadBalancerArn()),
                () -> assertHttpRefused(() -> service.modifyListener(REGION, arn, "HTTP", null, null, null, null, null)),
                () -> service.createRule(REGION, arn, List.of(pathPattern("/a/*")), 10,
                        List.of(forwardAction(grpc)), Map.of()));

        assertEquals("HTTPS", listener.getProtocol());
    }

    private static void assertHttpRefused(Executable call) {
        assertRefused("InvalidLoadBalancerAction", "Listener protocol 'HTTP' is not supported with a target group with "
                + "the protocol-version 'GRPC'", call);
    }

    private String createGrpcTargetGroup(String name) {
        return service.createTargetGroup(REGION, name, "HTTP", "GRPC", 50051, "vpc-a", "ip", null, null, null, null,
                null, null, null, null, null, null, Map.of()).getTargetGroupArn();
    }

    private Listener createHttpsListener(String loadBalancerName, String targetGroupArn) {
        String lbArn = service.createLoadBalancer(REGION, loadBalancerName, "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        return service.createListener(REGION, lbArn, "HTTPS", 9443, null, List.of(HELD_CERTIFICATE),
                List.of(forwardAction(targetGroupArn)), List.of(), Map.of());
    }

    @Test
    void restorePreservesGrpcCodesFromOlderCloudFormationSnapshots() {
        TargetGroup group = service.createTargetGroup(REGION, "grpc-rollback", "HTTP", "GRPC", 50051,
                "vpc-local", "ip", null, null, null, "/grpc.health.v1.Health/Check",
                null, null, null, null, null, null, Map.of());
        String arn = group.getTargetGroupArn();
        service.modifyTargetGroup(REGION, arn, null, null, null, null, null, null, null, null, null, "5,7");
        assertEquals("5,7", ElbV2Service.effectiveGrpcMatcher(storedGroup(arn)));

        TargetGroup saved = new TargetGroup();
        saved.setHealthCheckProtocol("HTTP");
        saved.setHealthCheckPath("/grpc.health.v1.Health/Check");
        saved.setMatcher("0-2");
        service.restoreHealthCheck(REGION, arn, saved);
        assertEquals("0-2", ElbV2Service.effectiveGrpcMatcher(storedGroup(arn)));
    }

    @Test
    void modifyStillRejectsIntervalBelowRangeWhenRestoreWouldAccept() {
        String arn = healthCheckedGroup("strict-interval", "HTTP", "instance", "HTTP", "/", "200").getTargetGroupArn();
        Integer before = storedGroup(arn).getHealthCheckIntervalSeconds();

        AwsException error = assertThrows(AwsException.class,
                () -> service.modifyTargetGroup(REGION, arn, null, null, null, null, 1, null, null, null, null));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals(before, storedGroup(arn).getHealthCheckIntervalSeconds());
    }

    /** A Lambda target group, with a {@code port} and {@code healthCheckEnabled} as the request gives them. */
    private TargetGroup lambdaGroup(String name, Integer port, Boolean healthCheckEnabled) {
        return service.createTargetGroup(REGION, name, null, null, port, null, "lambda", null, null,
                healthCheckEnabled, null, null, null, null, null, null, null, Map.of());
    }

    private TargetGroup healthCheckedGroup(String name, String protocol, String targetType,
                                           String healthCheckProtocol, String healthCheckPath, String matcher) {
        return service.createTargetGroup(REGION, name, protocol, null, 80, "vpc-a", targetType, healthCheckProtocol,
                null, null, healthCheckPath, null, null, null, null, matcher, null, Map.of());
    }

    private TargetGroup storedGroup(String arn) {
        return service.describeTargetGroups(REGION, null, List.of(arn), null).getFirst();
    }

    private String createTargetGroup(String name) {
        return createTargetGroup(service, name);
    }

    private static String createTargetGroup(ElbV2Service on, String name) {
        return on.createTargetGroup(
                REGION, name, "HTTP", "HTTP1", 9999, "vpc-a", "instance",
                "HTTP", "traffic-port", true, "/v1/ready", 30, 5, 5, 2, "200",
                "ipv4", Map.of()).getTargetGroupArn();
    }

    private String createListener(String loadBalancerName, String targetGroupArn) {
        String lbArn = service.createLoadBalancer(
                REGION, loadBalancerName, "internal", "application", "ipv4",
                ALB_SUBNETS, List.of("sg-a"), Map.of()).getLoadBalancerArn();
        return service.createListener(
                REGION, lbArn, "HTTP", 80, null, List.of(),
                List.of(forwardAction(targetGroupArn)), List.of(), Map.of()).getListenerArn();
    }

    /** The ARNs the describe names, in order; which of them is the default is pinned elsewhere. */
    private static String serverCertificate(String name) {
        return "arn:aws:iam::000000000000:server-certificate/" + name;
    }

    /** What the load balancer's ceiling counts: every certificate but each listener's default. */
    private int countedCertificates(String... listenerArns) {
        int counted = 0;
        for (String listenerArn : listenerArns) {
            for (ElbV2Service.ListenerCertificate certificate
                    : service.describeListenerCertificates(REGION, listenerArn)) {
                if (!certificate.isDefault()) {
                    counted++;
                }
            }
        }
        return counted;
    }

    /**
     * Holds one listener's certificate write between the ceiling it counts and the write itself,
     * which is where a sibling listener's write lands in the window this closes.
     */
    private void pauseWriteAfterCountingTheCeiling(String listenerArn, CountDownLatch reached,
                                                   CountDownLatch release) {
        doAnswer(call -> {
            Function<Supplier<Boolean>, Boolean> admission = call.getArgument(5);
            BooleanSupplier publication = call.getArgument(3);
            boolean pause = listenerArn.equals(call.getArgument(0, Listener.class).getListenerArn())
                    && reached.getCount() > 0;
            return admission.apply(() -> {
                if (pause) {
                    reached.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS), "the paused write was not released");
                    } catch (InterruptedException interruption) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("the paused write was interrupted", interruption);
                    }
                }
                return publication.getAsBoolean();
            });
        }).when(dataPlane).publishListener(any(Listener.class), anyString(), any(), any(), any(), any());
    }

    private List<String> describedCertificates(String listenerArn) {
        return service.describeListenerCertificates(REGION, listenerArn).stream()
                .map(ElbV2Service.ListenerCertificate::certificateArn).toList();
    }

    private static Action forwardAction(String targetGroupArn) {
        Action action = new Action();
        action.setType("forward");
        action.setTargetGroupArn(targetGroupArn);
        return action;
    }

    private static RuleCondition pathPattern(String value) {
        RuleCondition condition = new RuleCondition();
        condition.setField("path-pattern");
        condition.setValues(List.of(value));
        condition.setPathPatternValues(List.of(value));
        return condition;
    }

    static StorageFactory sharedStorageFactory() {
        return new SharedStorageFactory();
    }

    static ElbV2Service serviceWithStorage(StorageFactory storageFactory,
                                                   ElbV2DataPlane dataPlane,
                                                   ElbV2HealthChecker healthChecker) {
        Ec2Service ec2Service = mock(Ec2Service.class);
        stubAlbSubnets(ec2Service);
        return serviceWithStorage(storageFactory, dataPlane, healthChecker, ec2Service);
    }

    static ElbV2Service serviceWithStorage(StorageFactory storageFactory,
                                                   ElbV2DataPlane dataPlane,
                                                   ElbV2HealthChecker healthChecker,
                                                   Ec2Service ec2Service) {
        ElbV2Service service = new ElbV2Service();
        allowPublications(dataPlane);
        service.dataPlane = dataPlane;
        service.healthChecker = healthChecker;
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.ec2Service = ec2Service;
        service.storageFactory = storageFactory;
        service.initializeStorage();
        return service;
    }

    private static void stubAlbSubnets(Ec2Service ec2Service) {
        lenient().when(ec2Service.supplyWithSubnetReferencesHeld(anyString(), any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        lenient().doAnswer(invocation -> {
            invocation.<Runnable>getArgument(1).run();
            return null;
        }).when(ec2Service).runWithSubnetReferencesHeld(anyString(), any());
        Subnet subnetA = subnet("subnet-a", REGION + "a");
        Subnet subnetB = subnet("subnet-b", REGION + "b");
        lenient().when(ec2Service.requireSubnet(REGION, "subnet-a")).thenReturn(subnetA);
        lenient().when(ec2Service.requireSubnet(REGION, "subnet-b")).thenReturn(subnetB);
        lenient().when(ec2Service.describeSubnets(eq(REGION), eq(ALB_SUBNETS), eq(Map.of())))
                .thenReturn(List.of(subnetA, subnetB));
    }

    private static Subnet subnet(String subnetId, String availabilityZone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(subnetId);
        subnet.setAvailabilityZone(availabilityZone);
        subnet.setVpcId("vpc-a");
        return subnet;
    }

    /** A service that keeps its state in {@code dir}, as one Floci run does, so the next service reads it back. */
    private ElbV2Service persistentService(Path dir) {
        return serviceWithStorage(new PersistentStorageFactory(dir), dataPlane, healthChecker);
    }

    /** Files in a directory, so a second service reads back what the first wrote as JSON. */
    private static final class PersistentStorageFactory extends StorageFactory {
        private final Path dir;

        private PersistentStorageFactory(Path dir) {
            super(null, null);
            this.dir = dir;
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                     String fileName,
                                                     TypeReference<Map<String, V>> typeReference) {
            PersistentStorage<String, V> files = new PersistentStorage<>(dir.resolve(fileName), typeReference);
            files.load();
            return new AccountAwareStorageBackend<>(files, null, "000000000000");
        }
    }

    private static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        private SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                     String fileName,
                                                     TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName, ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
        }
    }

    /**
     * A balancer stored before the zone was looked up per region and type carries the one fixed
     * zone every balancer used to report; a restart gives it the zone of its region and type back.
     */
    @Test
    void aRestoredNetworkLoadBalancerTakesTheHostedZoneOfItsRegionAndType() {
        SharedStorageFactory storageFactory = new SharedStorageFactory();
        ElbV2Service first = serviceWithStorage(storageFactory, mock(ElbV2DataPlane.class),
                mock(ElbV2HealthChecker.class));
        first.createLoadBalancer(REGION, "stored-nlb", "internal", "network", "ipv4",
                ALB_SUBNETS, List.of(), Map.of());
        first.describeLoadBalancers(REGION, null, List.of("stored-nlb"), null, null).getFirst()
                .setCanonicalHostedZoneId("Z35SXDOTRQ7X7K");

        ElbV2Service reloaded = serviceWithStorage(storageFactory, mock(ElbV2DataPlane.class),
                mock(ElbV2HealthChecker.class));
        assertEquals("Z35SXDOTRQ7X7K", reloaded.describeLoadBalancers(REGION, null, List.of("stored-nlb"), null, null)
                .getFirst().getCanonicalHostedZoneId());

        reloaded.restorePersistedRuntime();

        assertEquals(AwsRegionFacts.nlbHostedZoneId(REGION).orElseThrow(),
                reloaded.describeLoadBalancers(REGION, null, List.of("stored-nlb"), null, null)
                        .getFirst().getCanonicalHostedZoneId());
    }

    @Test
    void subnetAndVpcDependenciesComeFromPersistedLoadBalancersOnly(@TempDir Path dir) {
        ElbV2Service first = persistentService(dir);
        String arn = first.createLoadBalancer(REGION, "stored-dependency", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of()).getLoadBalancerArn();
        String targetGroup = first.createTargetGroup(REGION, "independent-group", "HTTP", "HTTP1", 80,
                "vpc-a", "instance", "HTTP", "traffic-port", true, "/", 30, 5, 5, 2, "200",
                "ipv4", Map.of()).getTargetGroupArn();
        ElbV2Service restored = persistentService(dir);
        assertTrue(restored.hasSubnetDependency(REGION, "subnet-a"));
        assertTrue(restored.hasSubnetDependency(REGION, "subnet-b"));
        assertTrue(restored.hasVpcDependency(REGION, "vpc-a"));
        assertFalse(restored.hasSubnetDependency("us-east-1", "subnet-a"));
        assertFalse(restored.hasVpcDependency("us-east-1", "vpc-a"));
        assertFalse(restored.hasSubnetDependency(REGION, "subnet-unrelated"));
        restored.deleteLoadBalancer(REGION, arn);
        ElbV2Service afterDelete = persistentService(dir);
        assertFalse(afterDelete.hasSubnetDependency(REGION, "subnet-a"));
        assertFalse(afterDelete.hasVpcDependency(REGION, "vpc-a"));
        assertEquals(targetGroup, afterDelete.describeTargetGroups(REGION, null,
                List.of(targetGroup), null).getFirst().getTargetGroupArn());
    }

    /**
     * A balancer saved before CreateLoadBalancer required subnets has no zones and no VPC. Its first
     * SetSubnets gives it both, taking the VPC of those subnets, since it has none of its own to keep.
     */
    @Test
    void aBalancerSavedWithoutSubnetsTakesTheVpcOfItsFirstSetSubnets() {
        LoadBalancer saved = service.createLoadBalancer(REGION, "saved-subnetless", "internal", "application",
                "ipv4", ALB_SUBNETS, List.of(), Map.of());
        saved.setAvailabilityZones(new ArrayList<>());
        saved.setVpcId(null);
        Subnet subnetC = subnet("subnet-c", REGION + "a");
        subnetC.setVpcId("vpc-b");
        Subnet subnetD = subnet("subnet-d", REGION + "b");
        subnetD.setVpcId("vpc-b");
        when(ec2Service.describeSubnets(REGION, List.of("subnet-c", "subnet-d"), Map.of()))
                .thenReturn(List.of(subnetC, subnetD));

        service.setSubnets(REGION, saved.getLoadBalancerArn(), List.of("subnet-c", "subnet-d"));

        LoadBalancer moved = service.describeLoadBalancers(REGION, List.of(saved.getLoadBalancerArn()), null,
                null, null).getFirst();
        assertEquals("vpc-b", moved.getVpcId());
        assertEquals(List.of("subnet-c", "subnet-d"),
                moved.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
    }

    /**
     * SetSubnets counts the subnets the way CreateLoadBalancer does: one subnet for an Application Load
     * Balancer gets the refusal CreateLoadBalancer gives it, before the subnet is looked up, and the
     * balancer keeps its zones and its VPC.
     */
    @Test
    void anApplicationLoadBalancerMovedOntoOneSubnetIsRefusedBeforeTheSubnetIsLookedUp() {
        LoadBalancer lb = service.createLoadBalancer(REGION, "set-one-subnet", "internal", "application", "ipv4",
                ALB_SUBNETS, List.of(), Map.of());
        // Stubbed so that a lookup before the count would reach the zone check, not a SubnetNotFound from the mock.
        lenient().when(ec2Service.describeSubnets(REGION, List.of("subnet-a"), Map.of()))
                .thenReturn(List.of(subnet("subnet-a", REGION + "a")));
        clearInvocations(ec2Service);

        AwsException refusal = assertThrows(AwsException.class,
                () -> service.setSubnets(REGION, lb.getLoadBalancerArn(), List.of("subnet-a")));

        assertEquals("ValidationError", refusal.getErrorCode());
        assertEquals("At least two subnets in two different Availability Zones must be specified",
                refusal.getMessage());
        assertEquals(400, refusal.getHttpStatus());
        LoadBalancer kept = service.describeLoadBalancers(REGION, List.of(lb.getLoadBalancerArn()), null, null,
                null).getFirst();
        assertEquals(ALB_SUBNETS, kept.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
        assertEquals("vpc-a", kept.getVpcId());
        verify(ec2Service, never()).describeSubnets(anyString(), anyList(), any());
    }

    /**
     * A Network or Gateway Load Balancer can be in a single Availability Zone, so SetSubnets onto one
     * subnet is taken: the Network Load Balancer leaves one of its two subnets, and the Gateway Load
     * Balancer, which AWS lets add subnets but not drop them, is set onto the one it is on.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"network|subnet-a,subnet-b", "gateway|subnet-a"})
    void aNetworkOrGatewayLoadBalancerCanBeSetOntoOneSubnet(String type, String createdOn) {
        when(ec2Service.describeSubnets(REGION, List.of("subnet-a"), Map.of()))
                .thenReturn(List.of(subnet("subnet-a", REGION + "a")));
        LoadBalancer lb = service.createLoadBalancer(REGION, "set-one-" + type, "internal", type, "ipv4",
                List.of(createdOn.split(",")), List.of(), Map.of());

        service.setSubnets(REGION, lb.getLoadBalancerArn(), List.of("subnet-a"));

        assertEquals(List.of("subnet-a"), service.describeLoadBalancers(REGION, List.of(lb.getLoadBalancerArn()),
                null, null, null).getFirst().getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
    }

    /**
     * setSubnets counts only a list that names subnets; the SetSubnets action refuses an empty one before
     * it gets here. A CloudFormation update moves a balancer an earlier Floci version saved without
     * subnets onto the template's subnets, and when the update rolls back, the move back onto none is taken.
     */
    @Test
    void aRollbackOntoNoSubnetsIsNotCounted() {
        LoadBalancer saved = service.createLoadBalancer(REGION, "saved-without-subnets", "internal", "application",
                "ipv4", ALB_SUBNETS, List.of(), Map.of());
        saved.setAvailabilityZones(new ArrayList<>());
        saved.setVpcId(null);
        service.setSubnets(REGION, saved.getLoadBalancerArn(), ALB_SUBNETS);

        service.setSubnets(REGION, saved.getLoadBalancerArn(), List.of());

        assertTrue(service.describeLoadBalancers(REGION, List.of(saved.getLoadBalancerArn()), null, null, null)
                .getFirst().getAvailabilityZones().isEmpty());
    }

    /**
     * Through setSubnets with one subnet: the count depends on the balancer's type, so a balancer that
     * does not exist is reported first.
     */
    @Test
    void setSubnetsOntoOneSubnetReportsAMissingBalancerFirst() {
        AwsException refusal = assertThrows(AwsException.class, () -> service.setSubnets(REGION,
                "arn:aws:elasticloadbalancing:" + REGION + ":000000000000:loadbalancer/app/missing/0123456789abcdef",
                List.of("subnet-a")));

        assertEquals("LoadBalancerNotFound", refusal.getErrorCode());
        verify(ec2Service, never()).describeSubnets(anyString(), anyList(), any());
    }
}
