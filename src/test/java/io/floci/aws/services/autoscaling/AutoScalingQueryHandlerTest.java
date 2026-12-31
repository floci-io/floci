package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.autoscaling.AutoScalingXmlAssertions.XML_NAMESPACE;
import static io.floci.aws.services.autoscaling.AutoScalingXmlAssertions.assertModeledNamespace;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.mock;

class AutoScalingQueryHandlerTest {

    private static final String REGION = "us-east-1";

    @ParameterizedTest
    @MethodSource("malformedTagPropagationValues")
    void malformedTagPropagationIsRejectedBeforeServiceCalls(String action, String flag) {
        AutoScalingService service = mock(AutoScalingService.class);
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "missing");
        params.add("Tags.member.1.Key", "valid");
        params.add("Tags.member.1.ResourceId", "missing");
        params.add("Tags.member.1.PropagateAtLaunch", "true");
        params.add("Tags.member.2.Key", "invalid");
        params.add("Tags.member.2.ResourceId", "missing");
        params.add("Tags.member.2.PropagateAtLaunch", flag);

        Response response = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class)).handle(action, params, REGION);

        assertEquals(400, response.getStatus(), action);
        assertTrue(response.getEntity().toString().contains("<Code>MalformedInput</Code>"), action);
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateAutoScalingGroup", "CreateOrUpdateTags", "DeleteTags"})
    void sparseMalformedTagPropagationIsRejectedBeforeServiceCalls(String action) {
        AutoScalingService service = mock(AutoScalingService.class);
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "missing");
        params.add("Tags.member.3.Key", "invalid");
        params.add("Tags.member.3.PropagateAtLaunch", "yes");

        Response response = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class)).handle(action, params, REGION);

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().contains("<Code>MalformedInput</Code>"));
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateAutoScalingGroup", "CreateOrUpdateTags", "DeleteTags"})
    void controlCharacterFlagReturnsParseableXml(String action) throws Exception {
        AutoScalingService service = mock(AutoScalingService.class);
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "missing");
        params.add("Tags.member.1.Key", "invalid");
        params.add("Tags.member.1.PropagateAtLaunch", "invalid" + (char) 0 + (char) 1);

        Response response = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class)).handle(action, params, REGION);

        assertEquals(400, response.getStatus());
        Element root = assertModeledNamespace(response.getEntity().toString());
        assertEquals("MalformedInput", root.getElementsByTagNameNS(XML_NAMESPACE, "Code").item(0).getTextContent());
        verifyNoInteractions(service);
    }

    @Test
    void sparseRequiredFlagErrorUsesOriginalMemberIndex() {
        AutoScalingService service = mock(AutoScalingService.class);
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("Tags.member.7.Key", "missing-flag");

        Response response = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class)).handle("CreateOrUpdateTags", params, REGION);

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().contains("Tags.member.7.PropagateAtLaunch is required"));
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateAutoScalingGroup", "CreateOrUpdateTags", "DeleteTags"})
    void memberWithoutKeyIsRejectedBeforeMutation(String action) {
        AutoScalingService service = mock(AutoScalingService.class);
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "missing");
        params.add("Tags.member.1.Key", "valid");
        params.add("Tags.member.1.PropagateAtLaunch", "true");
        params.add("Tags.member.3.PropagateAtLaunch", "false");

        Response response = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class)).handle(action, params, REGION);

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().contains("Tags.member.3.Key is required"));
        verifyNoInteractions(service);
    }

    private static Stream<Arguments> malformedTagPropagationValues() {
        return Stream.of("CreateAutoScalingGroup", "CreateOrUpdateTags", "DeleteTags")
                .flatMap(action -> Stream.of("", " ", "yes", "TRUE", "true ", " false")
                        .map(flag -> Arguments.of(action, flag)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repeatedDetachMembersCountEachDetachedInstanceOnce(boolean decrementDesiredCapacity) {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "repeated-detach", null, "lt", null, "1", null,
                0, 3, 3, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        service.ec2Service = mock(Ec2Service.class);
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("repeated-detach")).getFirst();
        for (String id : List.of("i-detached", "i-retained-one", "i-retained-two")) {
            AsgInstance instance = new AsgInstance();
            instance.setInstanceId(id);
            instance.setLifecycleState("InService");
            group.getInstances().add(instance);
        }
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "repeated-detach");
        params.add("ShouldDecrementDesiredCapacity", Boolean.toString(decrementDesiredCapacity));
        params.add("InstanceIds.member.1", "i-detached");
        params.add("InstanceIds.member.1", "i-detached");
        params.add("InstanceIds.member.3", "i-detached");

        Response response = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class)).handle("DetachInstances", params, REGION);

        assertEquals(200, response.getStatus());
        assertEquals(decrementDesiredCapacity ? 2 : 3, group.getDesiredCapacity());
        assertEquals(List.of("i-retained-one", "i-retained-two"),
                group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        verify(service.ec2Service).deleteSystemTag(
                REGION, List.of("i-detached"), "aws:autoscaling:groupName", "repeated-detach");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AttachInstances", "DetachInstances", "SetInstanceProtection", "EnterStandby", "ExitStandby"})
    void instanceMutationsRetainSparseOrderedAndRepeatedMembers(String action) {
        AutoScalingService service = mock(AutoScalingService.class);
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "indexed-instances");
        params.add("ShouldDecrementDesiredCapacity", "true");
        params.add("ProtectedFromScaleIn", "true");
        params.add("InstanceIds.member.999999999999999999999999", "i-large");
        params.add("InstanceIds.member.10", "i-ten");
        params.add("InstanceIds.member.2", "i-two");
        params.add("InstanceIds.member.2", "i-repeated");
        params.add("InstanceIds.member.01", "ignored");
        params.add("InstanceIds.member.3.Other", "ignored");
        List<String> expected = List.of("i-two", "i-repeated", "i-ten", "i-large");

        assertEquals(200, handler.handle(action, params, REGION).getStatus());

        if ("AttachInstances".equals(action)) {
            verify(service).attachInstances(REGION, "indexed-instances", expected);
        } else if ("DetachInstances".equals(action)) {
            verify(service).detachInstances(REGION, "indexed-instances", expected, true);
        } else if ("SetInstanceProtection".equals(action)) {
            verify(service).setInstanceProtection(REGION, "indexed-instances", expected, true);
        } else if ("EnterStandby".equals(action)) {
            verify(service).enterStandby(REGION, "indexed-instances", expected, true);
        } else {
            verify(service).exitStandby(REGION, "indexed-instances", expected);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"AttachInstances", "DetachInstances", "SetInstanceProtection"})
    void instanceMutationsValidateMembersAfterGapBeforeChangingGroup(String action) {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "indexed-validation", null, "lt", null, "1", null,
                0, 3, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("indexed-validation")).getFirst();
        service.ec2Service = mock(Ec2Service.class);
        AsgInstance original = new AsgInstance();
        original.setInstanceId("i-original");
        original.setLifecycleState("InService");
        group.getInstances().add(original);
        AsgInstance moving = new AsgInstance();
        moving.setInstanceId("i-moving");
        moving.setLifecycleState("EnteringStandby");
        group.getInstances().add(moving);
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "indexed-validation");
        params.add("ProtectedFromScaleIn", "true");
        params.add("ShouldDecrementDesiredCapacity", "true");
        params.add("InstanceIds.member.1", "AttachInstances".equals(action) ? "i-new" : "i-original");
        params.add("InstanceIds.member.3", "SetInstanceProtection".equals(action) ? "i-missing" : "i-moving");
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));

        Response response = handler.handle(action, params, REGION);

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().contains("<Code>ValidationError</Code>"));
        assertEquals(List.of("i-original", "i-moving"),
                group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        assertEquals(1, group.getDesiredCapacity());
        assertEquals("InService", original.getLifecycleState());
        assertEquals("EnteringStandby", moving.getLifecycleState());
        assertFalse(original.isProtectedFromScaleIn());
        verifyNoInteractions(service.ec2Service);
    }

    @ParameterizedTest
    @CsvSource({
        "CapacityReservationIds,cr-0123456789abcdef0",
        "CapacityReservationResourceGroupArns,arn:aws:resource-groups:us-east-1:000000000000:group/capacity"
    })
    void capacityReservationMembersRetainSparseTargetsAndRejectMultipleTargets(String field, String target) {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "indexed-capacity");
        params.add("LaunchTemplate.LaunchTemplateId", "lt-original");
        params.add("MinSize", "0");
        params.add("MaxSize", "3");
        String prefix = "CapacityReservationSpecification.CapacityReservationTarget.";
        params.add(prefix + field + ".member.999999999999999999999999", target);
        params.add(prefix + field + ".member.01", "ignored");
        params.add(prefix + field + ".member.3.Other", "ignored");

        assertEquals(200, handler.handle("CreateAutoScalingGroup", params, REGION).getStatus());

        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of("indexed-capacity")).getFirst();
        assertEquals("CapacityReservationIds".equals(field) ? List.of(target) : List.of(),
                group.getCapacityReservationSpecification().getCapacityReservationIds());
        assertEquals("CapacityReservationResourceGroupArns".equals(field) ? List.of(target) : List.of(),
                group.getCapacityReservationSpecification().getCapacityReservationResourceGroupArns());

        params.add(prefix + field + ".member.2", target + "-other");
        Response rejected = handler.handle("UpdateAutoScalingGroup", params, REGION);
        assertEquals(400, rejected.getStatus());
        assertTrue(rejected.getEntity().toString().contains(AutoScalingService.MULTIPLE_CAPACITY_RESERVATION_TARGETS_MESSAGE));
        assertEquals("CapacityReservationIds".equals(field) ? List.of(target) : List.of(),
                group.getCapacityReservationSpecification().getCapacityReservationIds());
        assertEquals("CapacityReservationResourceGroupArns".equals(field) ? List.of(target) : List.of(),
                group.getCapacityReservationSpecification().getCapacityReservationResourceGroupArns());
    }

    @Test
    void describeAutoScalingInstancesEmptyUsesModeledNamespace() throws Exception {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));

        Response response = handler.handle("DescribeAutoScalingInstances", new MultivaluedHashMap<>(), REGION);

        assertEquals(200, response.getStatus());
        String xml = (String) response.getEntity();
        Element root = assertModeledNamespace(xml);
        NodeList collections = root.getElementsByTagNameNS(XML_NAMESPACE, "AutoScalingInstances");
        assertEquals(1, collections.getLength());
        Element instances = (Element) collections.item(0);
        assertEquals(0, instances.getElementsByTagName("*").getLength());
    }

    @Test
    void startAndDescribeInstanceRefreshUseAwsQueryXmlShape() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION,
                "query-asg",
                null,
                "lt-original",
                null,
                "1",
                null,
                0,
                3,
                1,
                300,
                List.of("us-east-1a"),
                List.of(),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(), Map.of(), AsgOptionalFields.none());

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> startParams = new MultivaluedHashMap<>();
        startParams.add("AutoScalingGroupName", "query-asg");
        startParams.add("DesiredConfiguration.LaunchTemplate.LaunchTemplateId", "lt-updated");
        startParams.add("DesiredConfiguration.LaunchTemplate.Version", "2");
        startParams.add("Preferences.MinHealthyPercentage", "90");
        startParams.add("Preferences.SkipMatching", "true");

        Response startResponse = handler.handle("StartInstanceRefresh", startParams, REGION);

        assertEquals(200, startResponse.getStatus());
        String startXml = (String) startResponse.getEntity();
        assertTrue(startXml.contains("<StartInstanceRefreshResponse"));
        assertTrue(startXml.contains("<StartInstanceRefreshResult>"));
        assertTrue(startXml.contains("<InstanceRefreshId>"));
        String refreshId = service.describeInstanceRefreshes(REGION, "query-asg", List.of(), null, null)
                .instanceRefreshes().getFirst().getInstanceRefreshId();

        MultivaluedHashMap<String, String> describeParams = new MultivaluedHashMap<>();
        describeParams.add("AutoScalingGroupName", "query-asg");
        describeParams.add("InstanceRefreshIds.member.1", refreshId);

        Response describeResponse = handler.handle("DescribeInstanceRefreshes", describeParams, REGION);

        assertEquals(200, describeResponse.getStatus());
        String describeXml = (String) describeResponse.getEntity();
        assertTrue(describeXml.contains("<DescribeInstanceRefreshesResponse"));
        assertTrue(describeXml.contains("<InstanceRefreshes>"));
        assertTrue(describeXml.contains("<InstanceRefreshId>" + refreshId + "</InstanceRefreshId>"));
        assertTrue(describeXml.contains("<AutoScalingGroupName>query-asg</AutoScalingGroupName>"));
        assertTrue(describeXml.contains("<Status>Successful</Status>"));
        assertTrue(describeXml.contains("<PercentageComplete>100</PercentageComplete>"));
        assertTrue(describeXml.contains("<InstancesToUpdate>0</InstancesToUpdate>"));
        assertTrue(describeXml.contains("<DesiredConfiguration>"));
        assertTrue(describeXml.contains("<LaunchTemplateId>lt-updated</LaunchTemplateId>"));
        assertTrue(describeXml.contains("<Version>2</Version>"));
        assertTrue(describeXml.contains("<Preferences>"));
        assertTrue(describeXml.contains("<MinHealthyPercentage>90</MinHealthyPercentage>"));
        assertTrue(describeXml.contains("<SkipMatching>true</SkipMatching>"));
    }

    @Test
    void updateAutoScalingGroupRejectsDesiredConfigurationChangeDuringActiveInstanceRefresh() throws Exception {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION,
                "query-asg",
                null,
                "lt-original",
                null,
                "1",
                null,
                0,
                3,
                1,
                300,
                List.of("us-east-1a"),
                List.of(),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(),
                Map.of(), AsgOptionalFields.none());
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-original");
        instance.setAvailabilityZone("us-east-1a");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        instance.setLaunchTemplateId("lt-original");
        instance.setLaunchTemplateVersion("1");
        service.describeAutoScalingGroups(REGION, List.of("query-asg"))
                .getFirst()
                .getInstances()
                .add(instance);

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> startParams = new MultivaluedHashMap<>();
        startParams.add("AutoScalingGroupName", "query-asg");
        startParams.add("DesiredConfiguration.LaunchTemplate.LaunchTemplateId", "lt-refresh");
        startParams.add("DesiredConfiguration.LaunchTemplate.Version", "2");
        assertEquals(200, handler.handle("StartInstanceRefresh", startParams, REGION).getStatus());

        MultivaluedHashMap<String, String> updateParams = new MultivaluedHashMap<>();
        updateParams.add("AutoScalingGroupName", "query-asg");
        updateParams.add("LaunchTemplate.LaunchTemplateId", "lt-next");
        updateParams.add("LaunchTemplate.Version", "3");

        Response response = handler.handle("UpdateAutoScalingGroup", updateParams, REGION);

        assertEquals(400, response.getStatus());
        String xml = (String) response.getEntity();
        assertTrue(xml.contains("<Code>ValidationError</Code>"));
        assertTrue(xml.contains(AutoScalingService.ACTIVE_INSTANCE_REFRESH_DESIRED_CONFIGURATION_MESSAGE));
        assertModeledNamespace(xml);
    }

    @Test
    void describeAutoScalingGroupsIncludesInstanceLaunchTemplateMetadata() throws Exception {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION,
                "query-asg",
                null,
                "lt-current",
                null,
                "$Latest",
                null,
                0,
                3,
                1,
                300,
                List.of("us-east-1a"),
                List.of(),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(), Map.of(), AsgOptionalFields.none());
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-current");
        instance.setAvailabilityZone("us-east-1a");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        instance.setLaunchTemplateId("lt-current");
        instance.setLaunchTemplateVersion("7");
        service.describeAutoScalingGroups(REGION, List.of("query-asg"))
                .getFirst()
                .getInstances()
                .add(instance);

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupNames.member.1", "query-asg");

        Response response = handler.handle("DescribeAutoScalingGroups", params, REGION);

        assertEquals(200, response.getStatus());
        String xml = (String) response.getEntity();
        assertTrue(xml.contains("<InstanceId>i-current</InstanceId>"));
        assertTrue(xml.contains("<LaunchTemplate>"));
        assertTrue(xml.contains("<LaunchTemplateId>lt-current</LaunchTemplateId>"));
        assertTrue(xml.contains("<Version>7</Version>"));
        assertModeledNamespace(xml);

        MultivaluedHashMap<String, String> instanceParams = new MultivaluedHashMap<>();
        instanceParams.add("InstanceIds.member.1", "i-current");
        Response instancesResponse = handler.handle("DescribeAutoScalingInstances", instanceParams, REGION);

        assertEquals(200, instancesResponse.getStatus());
        String instancesXml = (String) instancesResponse.getEntity();
        assertTrue(instancesXml.contains("<InstanceId>i-current</InstanceId>"));
        assertModeledNamespace(instancesXml);
    }

    @Test
    void setInstanceProtectionMutatesInstanceAndReturnsAwsQueryShape() throws Exception {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "protected-asg", null, "lt", null, "1", null,
                0, 2, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-protected");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("protected-asg")).getFirst().getInstances().add(instance);

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "protected-asg");
        params.add("InstanceIds.member.1", "i-protected");
        params.add("ProtectedFromScaleIn", "true");

        Response response = handler.handle("SetInstanceProtection", params, REGION);

        assertEquals(200, response.getStatus());
        Element root = assertModeledNamespace(response.getEntity().toString());
        assertEquals("SetInstanceProtectionResponse", root.getLocalName());
        NodeList results = root.getElementsByTagNameNS(XML_NAMESPACE, "SetInstanceProtectionResult");
        assertEquals(1, results.getLength());
        assertEquals(root, results.item(0).getParentNode());
        assertEquals(0, ((Element) results.item(0)).getElementsByTagName("*").getLength());
        assertTrue(service.describeAutoScalingInstances(REGION, List.of("i-protected"))
                .getFirst().instance().isProtectedFromScaleIn());
    }

    @Test
    void setInstanceHealthMutatesInstanceAndReturnsAwsQueryShape() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "health-asg", null, "lt", null, "1", null,
                0, 2, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-unhealthy");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("health-asg")).getFirst().getInstances().add(instance);

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("InstanceId", "i-unhealthy");
        params.add("HealthStatus", "Unhealthy");

        Response response = handler.handle("SetInstanceHealth", params, REGION);

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<SetInstanceHealthResponse"));
        assertEquals("Unhealthy", service.describeAutoScalingInstances(REGION, List.of("i-unhealthy"))
                .getFirst().instance().getHealthStatus());
    }

    @Test
    void setInstanceProtectionRejectsMissingProtectedFromScaleIn() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "no-protection-flag-asg", null, "lt", null, "1", null,
                0, 2, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-flagless");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("no-protection-flag-asg")).getFirst()
                .getInstances().add(instance);

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "no-protection-flag-asg");
        params.add("InstanceIds.member.1", "i-flagless");
        // ProtectedFromScaleIn deliberately omitted — it is a required member.

        Response response = handler.handle("SetInstanceProtection", params, REGION);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("ValidationError"));
        assertEquals(false, service.describeAutoScalingInstances(REGION, List.of("i-flagless"))
                .getFirst().instance().isProtectedFromScaleIn(),
                "a rejected request must not silently strip/apply protection");
    }

    @Test
    void setInstanceProtectionRejectsMalformedProtectedFromScaleIn() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "malformed-flag-asg", null, "lt", null, "1", null,
                0, 2, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 0, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-malformed");
        instance.setLifecycleState("InService");
        instance.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("malformed-flag-asg")).getFirst()
                .getInstances().add(instance);

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AutoScalingGroupName", "malformed-flag-asg");
        params.add("InstanceIds.member.1", "i-malformed");
        params.add("ProtectedFromScaleIn", "yes");

        Response response = handler.handle("SetInstanceProtection", params, REGION);

        assertEquals(400, response.getStatus());
        assertEquals(false, service.describeAutoScalingInstances(REGION, List.of("i-malformed"))
                .getFirst().instance().isProtectedFromScaleIn(),
                "a malformed boolean must not silently coerce to false and succeed");
    }

    @ParameterizedTest
    @CsvSource(nullValues = "omitted", value = {"omitted, Healthy", "true, Healthy", "false, Unhealthy"})
    void setInstanceHealthRespectsTheGracePeriodUnlessTheFlagIsFalse(String flag, String expected) {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, "grace-asg", null, "lt", null, "1", null,
                0, 2, 1, 300, List.of("us-east-1a"), List.of(), List.of(), List.of(),
                "EC2", 3600, List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-grace");
        instance.setLifecycleState("InService");
        instance.setInServiceSince(Instant.now());
        instance.setHealthStatus("Healthy");
        service.describeAutoScalingGroups(REGION, List.of("grace-asg")).getFirst().getInstances().add(instance);

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.add("InstanceId", "i-grace");
        params.add("HealthStatus", "Unhealthy");
        if (flag != null) {
            params.add("ShouldRespectGracePeriod", flag);
        }

        Response response = handler.handle("SetInstanceHealth", params, REGION);

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<SetInstanceHealthResponse"));
        assertEquals(expected, instance.getHealthStatus());
    }

    @Test
    void targetTrackingScalingPolicyUsesAwsQueryXmlShape() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION,
                "target-tracking-asg",
                null,
                "lt-current",
                null,
                "$Latest",
                null,
                0,
                3,
                1,
                300,
                List.of("us-east-1a"),
                List.of(),
                List.of(),
                List.of(),
                "EC2",
                0,
                List.of("Default"),
                Map.of(), Map.of(), AsgOptionalFields.none());

        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        MultivaluedHashMap<String, String> putParams = new MultivaluedHashMap<>();
        putParams.add("AutoScalingGroupName", "target-tracking-asg");
        putParams.add("PolicyName", "cpu-target");
        putParams.add("PolicyType", "TargetTrackingScaling");
        putParams.add("EstimatedInstanceWarmup", "180");
        putParams.add("TargetTrackingConfiguration.PredefinedMetricSpecification.PredefinedMetricType",
                "ASGAverageCPUUtilization");
        putParams.add("TargetTrackingConfiguration.TargetValue", "55.5");

        Response putResponse = handler.handle("PutScalingPolicy", putParams, REGION);

        assertEquals(200, putResponse.getStatus());
        assertTrue(((String) putResponse.getEntity()).contains("<PolicyARN>"));

        MultivaluedHashMap<String, String> describeParams = new MultivaluedHashMap<>();
        describeParams.add("AutoScalingGroupName", "target-tracking-asg");
        describeParams.add("PolicyNames.member.1", "cpu-target");

        Response describeResponse = handler.handle("DescribePolicies", describeParams, REGION);

        assertEquals(200, describeResponse.getStatus());
        String xml = (String) describeResponse.getEntity();
        assertTrue(xml.contains("<PolicyName>cpu-target</PolicyName>"));
        assertTrue(xml.contains("<PolicyType>TargetTrackingScaling</PolicyType>"));
        assertTrue(xml.contains("<EstimatedInstanceWarmup>180</EstimatedInstanceWarmup>"));
        assertTrue(xml.contains("<TargetTrackingConfiguration>"));
        assertTrue(xml.contains("<PredefinedMetricSpecification>"));
        assertTrue(xml.contains("<PredefinedMetricType>ASGAverageCPUUtilization</PredefinedMetricType>"));
        assertTrue(xml.contains("<TargetValue>55.5</TargetValue>"));
    }

    @Test
    void createAutoScalingGroupWithMixedInstancesPolicyUsesAwsQueryXmlShape() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));

        MultivaluedHashMap<String, String> createParams = new MultivaluedHashMap<>();
        createParams.add("AutoScalingGroupName", "mixed-asg");
        createParams.add("MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification.LaunchTemplateId",
                "lt-mixed");
        createParams.add("MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification.Version", "3");
        createParams.add("MixedInstancesPolicy.LaunchTemplate.Overrides.member.1.InstanceType", "t4g.medium");
        createParams.add("MixedInstancesPolicy.LaunchTemplate.Overrides.member.2.InstanceType", "m7g.large");
        createParams.add("MixedInstancesPolicy.InstancesDistribution.OnDemandBaseCapacity", "1");
        createParams.add("MixedInstancesPolicy.InstancesDistribution.OnDemandPercentageAboveBaseCapacity", "25");
        createParams.add("MixedInstancesPolicy.InstancesDistribution.SpotAllocationStrategy", "capacity-optimized");
        createParams.add("MinSize", "0");
        createParams.add("MaxSize", "4");
        createParams.add("DesiredCapacity", "1");
        createParams.add("AvailabilityZones.member.1", "us-east-1a");

        Response createResponse = handler.handle("CreateAutoScalingGroup", createParams, REGION);

        assertEquals(200, createResponse.getStatus());

        MultivaluedHashMap<String, String> describeParams = new MultivaluedHashMap<>();
        describeParams.add("AutoScalingGroupNames.member.1", "mixed-asg");

        Response describeResponse = handler.handle("DescribeAutoScalingGroups", describeParams, REGION);

        assertEquals(200, describeResponse.getStatus());
        String xml = (String) describeResponse.getEntity();
        assertTrue(xml.contains("<MixedInstancesPolicy>"));
        assertTrue(xml.contains("<LaunchTemplateSpecification>"));
        assertTrue(xml.contains("<LaunchTemplateId>lt-mixed</LaunchTemplateId>"));
        assertTrue(xml.contains("<Version>3</Version>"));
        assertTrue(xml.contains("<Overrides>"));
        assertTrue(xml.contains("<InstanceType>t4g.medium</InstanceType>"));
        assertTrue(xml.contains("<InstanceType>m7g.large</InstanceType>"));
        assertTrue(xml.contains("<OnDemandBaseCapacity>1</OnDemandBaseCapacity>"));
        assertTrue(xml.contains("<OnDemandPercentageAboveBaseCapacity>25</OnDemandPercentageAboveBaseCapacity>"));
        assertTrue(xml.contains("<SpotAllocationStrategy>capacity-optimized</SpotAllocationStrategy>"));
    }

    @Test
    void overrideThatSetsOnlyInstanceRequirementsSurvivesCreateAndDescribe() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));

        String overrides = "MixedInstancesPolicy.LaunchTemplate.Overrides.member.";
        MultivaluedHashMap<String, String> createParams = new MultivaluedHashMap<>();
        createParams.add("AutoScalingGroupName", "requirements-asg");
        createParams.add("MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification.LaunchTemplateId", "lt-1");
        createParams.add(overrides + "1.InstanceRequirements.VCpuCount.Min", "2");
        createParams.add(overrides + "1.InstanceRequirements.VCpuCount.Max", "8");
        createParams.add(overrides + "1.InstanceRequirements.MemoryMiB.Min", "2048");
        createParams.add(overrides + "1.InstanceRequirements.CpuManufacturers.member.1", "intel");
        createParams.add(overrides + "2.InstanceType", "m6i.large");
        createParams.add("MinSize", "0");
        createParams.add("MaxSize", "3");
        createParams.add("AvailabilityZones.member.1", "us-east-1a");

        assertEquals(200, handler.handle("CreateAutoScalingGroup", createParams, REGION).getStatus());

        MultivaluedHashMap<String, String> describeParams = new MultivaluedHashMap<>();
        describeParams.add("AutoScalingGroupNames.member.1", "requirements-asg");
        Response describeResponse = handler.handle("DescribeAutoScalingGroups", describeParams, REGION);

        assertEquals(200, describeResponse.getStatus());
        String xml = (String) describeResponse.getEntity();
        assertTrue(xml.contains("<VCpuCount><Min>2</Min><Max>8</Max></VCpuCount>"));
        assertTrue(xml.contains("<MemoryMiB><Min>2048</Min></MemoryMiB>"));
        assertTrue(xml.contains("<CpuManufacturers><member>intel</member></CpuManufacturers>"));
        assertTrue(xml.contains("<InstanceType>m6i.large</InstanceType>"));
    }

    @Test
    void describeOmitsTheOptionalGroupFieldsTheCreateRequestNeverSet() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));

        MultivaluedHashMap<String, String> createParams = new MultivaluedHashMap<>();
        createParams.add("AutoScalingGroupName", "bare-asg");
        createParams.add("LaunchTemplate.LaunchTemplateId", "lt-1");
        createParams.add("MinSize", "0");
        createParams.add("MaxSize", "1");
        createParams.add("AvailabilityZones.member.1", "us-east-1a");

        assertEquals(200, handler.handle("CreateAutoScalingGroup", createParams, REGION).getStatus());

        MultivaluedHashMap<String, String> describeParams = new MultivaluedHashMap<>();
        describeParams.add("AutoScalingGroupNames.member.1", "bare-asg");
        String xml = (String) handler.handle("DescribeAutoScalingGroups", describeParams, REGION).getEntity();

        assertFalse(xml.contains("<DesiredCapacityType>"));
        assertFalse(xml.contains("<CapacityRebalance>"));
        assertFalse(xml.contains("<MaxInstanceLifetime>"));
        assertFalse(xml.contains("<DefaultInstanceWarmup>"));
    }
}
