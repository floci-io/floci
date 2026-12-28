package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetHealth;
import io.floci.aws.services.ssm.SsmCommandService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.autoscaling.TargetMatchers.onlyTarget;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyBoolean;
import static org.mockito.Mockito.anyList;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AutoScalingReconcilerTest {

    private static AutoScalingService scalingService() {
        AutoScalingService service = mock(AutoScalingService.class);
        doAnswer(invocation -> {
            Runnable adjustment = invocation.getArgument(1);
            adjustment.run();
            return null;
        }).when(service).reconcileIfPresent(any(), any());
        stubActivityRecording(service);
        return service;
    }

    @ParameterizedTest
    @MethodSource("targetCleanupFailures")
    void failedTargetCleanupKeepsMembershipUntilRetry(String phase, RuntimeException failure) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = cleanupGroup(phase, ec2Service);
        doThrow(failure).doNothing().when(elbV2Service)
                .deregisterTargets(eq("us-east-1"), eq("owned-target-group"), anyList());

        assertEquals(failure, assertThrows(RuntimeException.class, () -> reconciler.reconcile(asg)));

        assertEquals(List.of("i-cleanup"), asg.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        verify(asgService, never()).saveAutoScalingGroupIfPresent(asg);
        reconciler.reconcile(asg);
        assertEquals(List.of(), asg.getInstances());
        verify(elbV2Service, times(2)).deregisterTargets(eq("us-east-1"), eq("owned-target-group"),
                onlyTarget("i-cleanup"));
    }

    static Stream<Arguments> targetCleanupFailures() {
        return Stream.of("stale", "scale-in", "refresh").flatMap(phase -> Stream.of(
                Arguments.of(phase, new AwsException("Throttling", "retry target cleanup", 503)),
                Arguments.of(phase, new IllegalStateException("target storage write failed"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stale", "scale-in", "refresh"})
    void deletedTargetGroupDoesNotPreventOwnedCleanup(String phase) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = cleanupGroup(phase, ec2Service);
        asg.setTargetGroupARNs(List.of("deleted-target-group", "owned-target-group"));
        doThrow(new AwsException("TargetGroupNotFound", "deleted", 400)).when(elbV2Service)
                .deregisterTargets(eq("us-east-1"), eq("deleted-target-group"), anyList());

        reconciler.reconcile(asg);

        assertEquals(List.of(), asg.getInstances());
        verify(elbV2Service).deregisterTargets(eq("us-east-1"), eq("owned-target-group"), anyList());
    }

    @ParameterizedTest
    @MethodSource("targetCleanupFailures")
    void failedClassicCleanupKeepsMembershipUntilRetry(String phase, RuntimeException failure) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        ElbClassicService classic = mock(ElbClassicService.class);
        AutoScalingReconciler reconciler = new AutoScalingReconciler(
                asgService, ec2Service, elbV2Service, classic, null, mock(AutoScalingNotifications.class));
        AutoScalingGroup asg = cleanupGroup(phase, ec2Service);
        asg.setLoadBalancerNames(List.of("first", "second"));
        when(classic.deregisterInstances("us-east-1", "second", List.of("i-cleanup")))
                .thenThrow(failure).thenReturn(List.of());

        assertEquals(failure, assertThrows(RuntimeException.class, () -> reconciler.reconcile(asg)));

        assertEquals(List.of("i-cleanup"), asg.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        verify(asgService, never()).saveAutoScalingGroupIfPresent(asg);
        reconciler.reconcile(asg);
        assertEquals(List.of(), asg.getInstances());
        verify(classic, times(2)).deregisterInstances("us-east-1", "first", List.of("i-cleanup"));
        verify(classic, times(2)).deregisterInstances("us-east-1", "second", List.of("i-cleanup"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stale", "scale-in", "refresh"})
    void deletedClassicBalancerDoesNotPreventOwnedCleanup(String phase) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        ElbClassicService classic = mock(ElbClassicService.class);
        AutoScalingReconciler reconciler = new AutoScalingReconciler(
                asgService, ec2Service, elbV2Service, classic, null, mock(AutoScalingNotifications.class));
        AutoScalingGroup asg = cleanupGroup(phase, ec2Service);
        asg.setLoadBalancerNames(List.of("deleted", "remaining"));
        when(classic.deregisterInstances("us-east-1", "deleted", List.of("i-cleanup")))
                .thenThrow(new AwsException("LoadBalancerNotFound", "deleted", 400));

        reconciler.reconcile(asg);

        assertEquals(List.of(), asg.getInstances());
        verify(classic).deregisterInstances("us-east-1", "remaining", List.of("i-cleanup"));
    }

    private static AutoScalingGroup cleanupGroup(String phase, Ec2Service ec2Service) {
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("cleanup-asg");
        asg.setDesiredCapacity(0);
        asg.setTargetGroupARNs(List.of("owned-target-group"));
        asg.getInstances().add(instance("i-cleanup", switch (phase) {
            case "stale" -> "Pending";
            case "refresh" -> "Terminating";
            default -> "InService";
        }));
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-cleanup");
        ec2Instance.setState("stale".equals(phase) ? InstanceState.terminated() : InstanceState.running());
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.describeInstances("us-east-1", List.of("i-cleanup"), null))
                .thenReturn(List.of(reservation));
        when(ec2Service.instanceContainerLiveness("i-cleanup")).thenAnswer(invocation ->
                "running".equals(ec2Instance.getState().getName()) ? ContainerLiveness.RUNNING : ContainerLiveness.NOT_RUNNING);
        doAnswer(invocation -> {
            ec2Instance.setState(InstanceState.terminated());
            return List.of();
        }).when(ec2Service).terminateInstances("us-east-1", List.of("i-cleanup"));
        return asg;
    }

    @Test
    void unknownEc2ContainerHealthPreservesMembershipAndTargetsUntilRetry() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(1);
        asg.setTargetGroupARNs(List.of("owned-target-group"));
        asg.getInstances().add(instance("i-probe", "InService"));
        when(ec2Service.describeInstances("us-east-1", List.of("i-probe"), null))
                .thenReturn(List.of(reservation(runningEc2Instance("i-probe"))));
        when(ec2Service.instanceContainerLiveness("i-probe"))
                .thenReturn(ContainerLiveness.UNKNOWN, ContainerLiveness.RUNNING);

        reconciler.reconcile(asg);
        assertEquals(List.of("i-probe"), asg.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        assertEquals(1, asg.getDesiredCapacity());

        reconciler.reconcile(asg);
        assertEquals(List.of("i-probe"), asg.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        verify(ec2Service, never()).terminateInstances(anyString(), anyList());
        verify(elbV2Service, never()).deregisterTargets(anyString(), anyString(), anyList());
    }

    @Test
    void pendingInstancesCountAsActiveCapacity() {
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.getInstances().add(instance("Pending"));
        asg.getInstances().add(instance("InService"));
        asg.getInstances().add(instance("Terminating"));
        asg.getInstances().add(instance("Terminated"));
        asg.getInstances().add(instance("Detached"));

        assertEquals(2, AutoScalingReconciler.activeCapacity(asg));
    }

    @Test
    void stopTerminatesReconcilerThread() throws Exception {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        Set<Thread> preexisting = Thread.getAllStackTraces().keySet();

        reconciler.start();
        Thread reconcilerThread = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> "asg-reconciler".equals(t.getName()) && !preexisting.contains(t))
                .findFirst().orElseThrow();

        reconciler.stop();
        reconcilerThread.join(5_000);

        assertFalse(reconcilerThread.isAlive());
    }

    @Test
    void reconcileCompletesSettledInstanceRefreshes() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);

        reconciler.reconcile(asg);

        verify(asgService).completeInstanceRefreshIfSettled("us-east-1", "app-asg");
    }

    @Test
    void malformedSavedConfigurationDoesNotSkipGroupPersistenceOrRefreshCheck() {
        AutoScalingService service = scalingService();
        Ec2Service ec2 = mock(Ec2Service.class);
        AutoScalingGroup group = new AutoScalingGroup();
        group.setRegion("us-east-1");
        group.setAutoScalingGroupName("bad-data");
        group.setDesiredCapacity(1);
        group.setLaunchConfigurationName("saved-bad-data");
        LaunchConfiguration configuration = new LaunchConfiguration();
        configuration.setImageId("ami-test");
        configuration.setInstanceType("t3.micro");
        configuration.setUserData("not base64!");
        configuration.setUserDataBase64Encoded(true);
        when(service.describeLaunchConfigurations("us-east-1", List.of("saved-bad-data")))
                .thenReturn(List.of(configuration));
        when(service.saveAutoScalingGroupIfPresent(group)).thenReturn(true);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(service, ec2, mock(ElbV2Service.class));
        assertDoesNotThrow(() -> reconciler.reconcile(group));
        assertEquals(0, group.getInstances().size());
        verify(service).saveAutoScalingGroupIfPresent(group);
        verify(service).completeInstanceRefreshIfSettled("us-east-1", "bad-data");
        verify(ec2, never()).runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(), any(),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull());
    }

    static Stream<Arguments> templateUserData() {
        return Stream.of(
                Arguments.of(null, "IyEvYmluL2Jhc2gKZWNobyBoaQo=", "#!/bin/bash\necho hi\n",
                        "IyEvYmluL2Jhc2gKZWNobyBoaQo="),
                Arguments.of("legacy text", null, "legacy text", "bGVnYWN5IHRleHQ="),
                Arguments.of("YQ==", null, "YQ==", "WVE9PQ=="),
                Arguments.of(null, null, null, null),
                Arguments.of(null, "", null, ""));
    }

    @ParameterizedTest
    @MethodSource("templateUserData")
    void scaleOutUsesRequestedLaunchTemplateVersionData(String storedText, String storedEncoding,
                                                        String expectedText, String expectedEncoding) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);
        asg.setDesiredCapacity(1);
        asg.setLaunchTemplateId("lt-123");
        asg.setLaunchTemplateVersion("1");
        asg.getTags().put("job-id", "2001");
        asg.getTags().put("control-plane-only", "true");
        asg.getTagPropagateAtLaunch().put("job-id", true);
        asg.getTagPropagateAtLaunch().put("control-plane-only", false);

        LaunchTemplate launchTemplate = new LaunchTemplate();
        launchTemplate.setLaunchTemplateId("lt-123");
        LaunchTemplate version = new LaunchTemplate();
        version.setLatestVersionNumber("1");
        version.getData().setImageId("ami-version-1");
        version.getData().setInstanceType("t3.micro");
        version.getData().setUserData(storedText);
        version.getData().setEncodedUserData(storedEncoding);
        LaunchTemplateData.MetadataOptions metadata = new LaunchTemplateData.MetadataOptions();
        metadata.setHttpTokens("required");
        metadata.setHttpEndpoint("enabled");
        metadata.setHttpPutResponseHopLimit(2);
        version.getData().setMetadataOptions(metadata);
        version.getData().setIamInstanceProfile(new LaunchTemplateData.IamInstanceProfile(
                "arn:aws:iam::000000000000:instance-profile/app-profile", null));
        when(ec2Service.iamInstanceProfileArn(version.getData()))
                .thenReturn("arn:aws:iam::000000000000:instance-profile/app-profile");
        List<Tag> instanceTags = List.of(new Tag("app.ClusterId", "development"));
        List<Tag> propagatedTags = List.of(new Tag("app.ClusterId", "development"), new Tag("job-id", "2001"),
                new Tag("aws:autoscaling:groupName", "app-asg"));
        version.getData().setTagSpecifications(List.of(
                new LaunchTemplateData.TagSpecification("instance", instanceTags)));
        when(ec2Service.describeLaunchTemplates("us-east-1", List.of("lt-123"), List.of(), Map.of()))
                .thenReturn(List.of(launchTemplate));
        when(ec2Service.describeLaunchTemplateVersions("us-east-1", "lt-123", null, List.of("1")))
                .thenReturn(List.of(version));
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-launched");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(eq("us-east-1"), eq("ami-version-1"), eq("t3.micro"),
                eq(1), eq(1), eq(null), eq(List.of()), eq(null), eq(null),
                anyList(), eq(expectedText),
                eq("arn:aws:iam::000000000000:instance-profile/app-profile"), eq(null),
                isNull(), eq(0), isNull(), eq(metadata), isNull(), eq(expectedEncoding),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull())).thenReturn(reservation);

        reconciler.reconcile(asg);

        assertEquals(1, asg.getInstances().size());
        assertEquals("i-launched", asg.getInstances().getFirst().getInstanceId());
        assertEquals("lt-123", asg.getInstances().getFirst().getLaunchTemplateId());
        assertEquals("1", asg.getInstances().getFirst().getLaunchTemplateVersion());
        ArgumentCaptor<List<Tag>> tags = ArgumentCaptor.captor();
        verify(ec2Service).runInstances(eq("us-east-1"), eq("ami-version-1"), eq("t3.micro"),
                eq(1), eq(1), eq(null), eq(List.of()), eq(null), eq(null),
                tags.capture(), eq(expectedText),
                eq("arn:aws:iam::000000000000:instance-profile/app-profile"), eq(null),
                isNull(), eq(0), isNull(), eq(metadata), isNull(), eq(expectedEncoding),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull());
        assertEquals(storedText, version.getData().getUserData());
        assertEquals(storedEncoding, version.getData().getEncodedUserData());
        assertEquals(propagatedTags.size(), tags.getValue().size());
        assertEquals("app.ClusterId", tags.getValue().get(0).getKey());
        assertEquals("development", tags.getValue().get(0).getValue());
        assertEquals("job-id", tags.getValue().get(1).getKey());
        assertEquals("2001", tags.getValue().get(1).getValue());
        assertEquals("aws:autoscaling:groupName", tags.getValue().get(2).getKey());
        assertEquals("app-asg", tags.getValue().get(2).getValue());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scaleOutTagsTheActualGroupNameOverConflictingTemplateAndGroupTags(boolean propagateGroupNameTag) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = launchTemplateAsg();
        asg.getTags().put("aws:autoscaling:groupName", "spoofed-group");
        asg.getTagPropagateAtLaunch().put("aws:autoscaling:groupName", propagateGroupNameTag);
        asg.getTags().put("shared", "group-value");
        asg.getTagPropagateAtLaunch().put("shared", true);
        asg.getTags().put("control-plane-only", "private");
        asg.getTagPropagateAtLaunch().put("control-plane-only", false);
        stubLaunchTemplate(ec2Service, "ami-version-1", "t3.micro");
        LaunchTemplate version = ec2Service.describeLaunchTemplateVersions("us-east-1", "lt-123", null, List.of("1"))
                .getFirst();
        version.getData().setTagSpecifications(List.of(new LaunchTemplateData.TagSpecification("instance", List.of(
                new Tag("aws:autoscaling:groupName", "spoofed-template"), new Tag("shared", "template-value"),
                new Tag("template-only", "kept")))));
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);
        when(ec2Service.runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), eq(false), isNull(), isNull()))
                .thenReturn(reservation(ec2Instance("i-tagged", InstanceState.pending())));

        reconciler.reconcile(asg);

        ArgumentCaptor<List<Tag>> tags = ArgumentCaptor.captor();
        verify(ec2Service).runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), tags.capture(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(),
                any(), anyBoolean(), any(), any(), any(), eq(false), isNull(), isNull());
        assertEquals(Map.of("aws:autoscaling:groupName", "app-asg", "shared", "group-value", "template-only", "kept"),
                tags.getValue().stream().collect(Collectors.toMap(Tag::getKey, Tag::getValue)));
        assertEquals("spoofed-group", asg.getTags().get("aws:autoscaling:groupName"));
    }

    @Test
    void capacityFallbackRetryStillTagsTheGroupName() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = launchTemplateAsg();
        CapacityReservationSpecification capacity = new CapacityReservationSpecification();
        capacity.setCapacityReservationPreference("capacity-reservations-first");
        asg.setCapacityReservationSpecification(capacity);
        stubLaunchTemplate(ec2Service, "ami-version-1", "t3.micro");
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);
        when(ec2Service.runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), eq(false), isNull(), any()))
                .thenThrow(new AwsException("InsufficientInstanceCapacity", "no reserved capacity", 400))
                .thenReturn(reservation(ec2Instance("i-fallback", InstanceState.pending())));

        reconciler.reconcile(asg);

        ArgumentCaptor<List<Tag>> tags = ArgumentCaptor.captor();
        verify(ec2Service, times(2)).runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), tags.capture(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(),
                any(), anyBoolean(), any(), any(), any(), eq(false), isNull(), any());
        for (List<Tag> launchTags : tags.getAllValues()) {
            assertEquals(Map.of("aws:autoscaling:groupName", "app-asg"),
                    launchTags.stream().collect(Collectors.toMap(Tag::getKey, Tag::getValue)));
        }
        assertEquals("i-fallback", asg.getInstances().getFirst().getInstanceId());
    }

    @Test
    void scaleOutTerminatesInstancesWhenGroupDisappears() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = launchTemplateAsg();
        stubLaunchTemplate(ec2Service, "ami-version-1", "t3.micro");
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(false);

        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-stale");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(eq("us-east-1"), eq("ami-version-1"), eq("t3.micro"),
                eq(1), eq(1), eq(null), eq(List.of()), eq(null), eq(null), onlyGroupNameTag("app-asg"),
                eq(null), eq(null), eq(null),
                isNull(), eq(0), isNull(), isNull(), isNull(), any(),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull())).thenReturn(reservation);

        reconciler.reconcile(asg);

        verify(ec2Service).terminateInstances("us-east-1", List.of("i-stale"));
        verify(asgService, never()).completeInstanceRefreshIfSettled("us-east-1", "app-asg");
    }

    @Test
    void scaleOutPassesTheLaunchTemplateBlockDeviceMappings() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = launchTemplateAsg();
        stubLaunchTemplate(ec2Service, "ami-version-1", "t3.micro");
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeType("gp3");
        LaunchTemplateData.BlockDeviceMapping root = new LaunchTemplateData.BlockDeviceMapping();
        root.setDeviceName("/dev/xvda");
        root.setEbs(ebs);
        ec2Service.describeLaunchTemplateVersions("us-east-1", "lt-123", null, List.of("1"))
                .getFirst().getData().setBlockDeviceMappings(List.of(root));
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-gp3");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), eq(false), isNull(), isNull())).thenReturn(reservation);

        reconciler.reconcile(asg);

        ArgumentCaptor<List<LaunchTemplateData.BlockDeviceMapping>> mappings = ArgumentCaptor.captor();
        verify(ec2Service).runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(), any(),
                anyBoolean(), any(), any(), mappings.capture(), eq(false), isNull(), isNull());
        assertEquals(List.of(root), mappings.getValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "targeted"})
    void scaleOutPassesTheLaunchTemplateCapacityReservationSpecification(String preference) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = launchTemplateAsg();
        stubLaunchTemplate(ec2Service, "ami-version-1", "t3.micro");
        LaunchTemplateData.CapacityReservationSpecification capacity =
                new LaunchTemplateData.CapacityReservationSpecification();
        LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
        target.setCapacityReservationId("cr-0123456789abcdef0");
        if ("none".equals(preference)) {
            capacity.setCapacityReservationPreference("none");
        } else {
            capacity.setCapacityReservationTarget(target);
        }
        ec2Service.describeLaunchTemplateVersions("us-east-1", "lt-123", null, List.of("1"))
                .getFirst().getData().setCapacityReservationSpecification(capacity);
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-gp3");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), eq(false), isNull(), eq(capacity))).thenReturn(reservation);

        reconciler.reconcile(asg);

        ArgumentCaptor<LaunchTemplateData.CapacityReservationSpecification> specification = ArgumentCaptor.captor();
        verify(ec2Service).runInstances(any(), any(), any(), any(Integer.class), any(Integer.class), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), eq(false), isNull(), specification.capture());
        assertEquals(capacity, specification.getValue());
    }

    @Test
    void scaleOutPersistsInstancesWhenGroupStillExists() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = launchTemplateAsg();
        stubLaunchTemplate(ec2Service, "ami-version-1", "t3.micro");
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);

        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-owned");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(eq("us-east-1"), eq("ami-version-1"), eq("t3.micro"),
                eq(1), eq(1), eq(null), eq(List.of()), eq(null), eq(null), onlyGroupNameTag("app-asg"),
                eq(null), eq(null), eq(null),
                isNull(), eq(0), isNull(), isNull(), isNull(), any(),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull())).thenReturn(reservation);

        reconciler.reconcile(asg);

        verify(asgService, times(2)).saveAutoScalingGroupIfPresent(asg);
        verify(ec2Service, never()).terminateInstances("us-east-1", List.of("i-owned"));
    }

    @Test
    void scaleOutForwardsLaunchConfigurationAssociatePublicIpAddressBothDirections() {
        // An LC that explicitly sets false must suppress the public IP even in a
        // MapPublicIpOnLaunch subnet, so false has to reach runInstances as
        // FALSE rather than null (null means "use the subnet default").
        assertLaunchConfigurationForwards(Boolean.FALSE);
        assertLaunchConfigurationForwards(Boolean.TRUE);
        assertLaunchConfigurationForwards(null);
    }

    private void assertLaunchConfigurationForwards(Boolean associatePublicIp) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);

        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(1);
        asg.setLaunchConfigurationName("app-lc");

        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("app-lc");
        lc.setImageId("ami-lc");
        lc.setInstanceType("t3.micro");
        lc.setAssociatePublicIpAddress(associatePublicIp);
        when(asgService.describeLaunchConfigurations("us-east-1", List.of("app-lc")))
                .thenReturn(List.of(lc));

        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-lc-launched");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(eq("us-east-1"), eq("ami-lc"), eq("t3.micro"),
                eq(1), eq(1), eq(null), anyList(), eq(null), eq(null),
                onlyGroupNameTag("app-asg"), eq(null), eq(null), eq(associatePublicIp),
                isNull(), eq(0), isNull(), isNull(), isNull(), any(),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull())).thenReturn(reservation);

        reconciler.reconcile(asg);

        verify(ec2Service).runInstances(eq("us-east-1"), eq("ami-lc"), eq("t3.micro"),
                eq(1), eq(1), eq(null), anyList(), eq(null), eq(null),
                onlyGroupNameTag("app-asg"), eq(null), eq(null), eq(associatePublicIp),
                isNull(), eq(0), isNull(), isNull(), isNull(), any(), anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull());
    }

    @Test
    void scaleOutStoresResolvedLaunchTemplateVersionForAliases() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);
        asg.setDesiredCapacity(1);
        asg.setLaunchTemplateId("lt-123");
        asg.setLaunchTemplateVersion("$Latest");

        LaunchTemplate launchTemplate = new LaunchTemplate();
        launchTemplate.setLaunchTemplateId("lt-123");
        LaunchTemplate version = new LaunchTemplate();
        version.setLatestVersionNumber("7");
        version.getData().setImageId("ami-version-7");
        version.getData().setInstanceType("t3.micro");
        when(ec2Service.describeLaunchTemplates("us-east-1", List.of("lt-123"), List.of(), Map.of()))
                .thenReturn(List.of(launchTemplate));
        when(ec2Service.describeLaunchTemplateVersions("us-east-1", "lt-123", null, List.of("$Latest")))
                .thenReturn(List.of(version));
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-launched");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(eq("us-east-1"), eq("ami-version-7"), eq("t3.micro"),
                eq(1), eq(1), eq(null), eq(List.of()), eq(null), eq(null),
                onlyGroupNameTag("app-asg"), eq(null), eq(null), eq(null),
                isNull(), eq(0), isNull(), isNull(), isNull(), any(),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull())).thenReturn(reservation);

        reconciler.reconcile(asg);

        assertEquals("$Latest", asg.getLaunchTemplateVersion());
        assertEquals("7", asg.getInstances().getFirst().getLaunchTemplateVersion());
    }

    @Test
    void scaleOutUsesMixedInstancesLaunchTemplateSpecification() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);
        asg.setDesiredCapacity(1);
        MixedInstancesPolicy policy = new MixedInstancesPolicy();
        MixedInstancesPolicy.LaunchTemplate launchTemplatePolicy =
                new MixedInstancesPolicy.LaunchTemplate();
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                new MixedInstancesPolicy.LaunchTemplateSpecification();
        specification.setLaunchTemplateId("lt-123");
        specification.setVersion("3");
        launchTemplatePolicy.setLaunchTemplateSpecification(specification);
        MixedInstancesPolicy.LaunchTemplateOverride override =
                new MixedInstancesPolicy.LaunchTemplateOverride();
        override.setInstanceType("t3.small");
        launchTemplatePolicy.setOverrides(List.of(override));
        policy.setLaunchTemplate(launchTemplatePolicy);
        asg.setMixedInstancesPolicy(policy);

        LaunchTemplate launchTemplate = new LaunchTemplate();
        launchTemplate.setLaunchTemplateId("lt-123");
        LaunchTemplate version = new LaunchTemplate();
        version.setLatestVersionNumber("3");
        version.getData().setImageId("ami-version-3");
        version.getData().setInstanceType("t3.micro");
        version.getData().setEncodedUserData("IyEvYmluL2Jhc2gKZWNobyBoaQo=");
        LaunchTemplateData.MetadataOptions metadata = new LaunchTemplateData.MetadataOptions();
        metadata.setHttpTokens("required");
        metadata.setHttpEndpoint("enabled");
        metadata.setHttpPutResponseHopLimit(2);
        version.getData().setMetadataOptions(metadata);
        when(ec2Service.describeLaunchTemplates("us-east-1", List.of("lt-123"), List.of(), Map.of()))
                .thenReturn(List.of(launchTemplate));
        when(ec2Service.describeLaunchTemplateVersions("us-east-1", "lt-123", null, List.of("3")))
                .thenReturn(List.of(version));
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-launched");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.runInstances(eq("us-east-1"), eq("ami-version-3"), eq("t3.small"),
                eq(1), eq(1), eq(null), eq(List.of()), eq(null), eq(null),
                onlyGroupNameTag("app-asg"), eq("#!/bin/bash\necho hi\n"), eq(null), eq(null),
                isNull(), eq(0), isNull(), eq(metadata), isNull(), any(),
                anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull())).thenReturn(reservation);

        reconciler.reconcile(asg);

        assertEquals(1, asg.getInstances().size());
        assertEquals("i-launched", asg.getInstances().getFirst().getInstanceId());
        assertEquals("lt-123", asg.getInstances().getFirst().getLaunchTemplateId());
        assertEquals("3", asg.getInstances().getFirst().getLaunchTemplateVersion());
        assertEquals("t3.small", asg.getInstances().getFirst().getInstanceType());
        verify(ec2Service).runInstances(eq("us-east-1"), eq("ami-version-3"), eq("t3.small"),
                eq(1), eq(1), eq(null), eq(List.of()), eq(null), eq(null),
                onlyGroupNameTag("app-asg"), eq("#!/bin/bash\necho hi\n"), eq(null), eq(null),
                isNull(), eq(0), isNull(), eq(metadata), isNull(), any(), anyBoolean(), isNull(), isNull(), any(), eq(false), isNull(), isNull());
        assertNull(version.getData().getUserData());
    }

    @Test
    void reconcilePreservesOtherGroupsAndManuallyRegisteredTargets() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        String targetGroup = "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/shared/123";
        when(elbV2Service.describeTargetHealth("us-east-1", targetGroup, List.of()))
                .thenReturn(List.of(targetHealth("i-blue"), targetHealth("i-green"), targetHealth("i-manual")));
        for (String id : List.of("i-blue", "i-green")) {
            AutoScalingGroup asg = new AutoScalingGroup();
            asg.setRegion("us-east-1");
            asg.setAutoScalingGroupName(id);
            asg.setDesiredCapacity(1);
            asg.setTargetGroupARNs(List.of(targetGroup));
            asg.getInstances().add(instance(id, "InService"));
            when(ec2Service.instanceContainerLiveness(id)).thenReturn(ContainerLiveness.RUNNING);

            reconciler.reconcile(asg);

            assertEquals(List.of(id), asg.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        }
        verify(elbV2Service, never()).deregisterTargets(anyString(), anyString(), anyList());
    }

    @Test
    void reconcileKeepsPendingInstancesWhileContainerLaunchIsStillInFlight() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(1);
        asg.getInstances().add(instance("i-pending", "Pending"));

        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-pending");
        ec2Instance.setState(InstanceState.pending());
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.describeInstances("us-east-1", List.of("i-pending"), null))
                .thenReturn(List.of(reservation));
        when(ec2Service.instanceContainerLiveness("i-pending")).thenReturn(ContainerLiveness.NOT_RUNNING);

        reconciler.reconcile(asg);

        assertEquals(1, asg.getInstances().size());
        assertEquals("i-pending", asg.getInstances().getFirst().getInstanceId());
        verify(ec2Service, never()).runInstances(
                eq("us-east-1"),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.anyInt(),
                ArgumentMatchers.anyInt(),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                ArgumentMatchers.any(),
                isNull(), eq(0), isNull(), isNull(), isNull(), any(),
                ArgumentMatchers.anyBoolean(),
                ArgumentMatchers.isNull(),
                ArgumentMatchers.isNull(),
                ArgumentMatchers.any(), eq(false), isNull(), isNull());
    }

    @Test
    void reconcilePrunesPendingInstancesWhenEc2InstanceIsTerminal() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-dead", "Pending"));
        asg.setTargetGroupARNs(List.of("arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/shared/123"));

        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-dead");
        ec2Instance.setState(InstanceState.terminated());
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.describeInstances("us-east-1", List.of("i-dead"), null))
                .thenReturn(List.of(reservation));

        reconciler.reconcile(asg);

        ArgumentCaptor<List<TargetDescription>> targets = ArgumentCaptor.captor();
        verify(elbV2Service).deregisterTargets(eq("us-east-1"),
                eq(asg.getTargetGroupARNs().getFirst()), targets.capture());
        assertEquals(List.of("i-dead"), targets.getValue().stream().map(TargetDescription::getId).toList());
        assertEquals(0, asg.getInstances().size());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Launching a new EC2 instance: i-dead  Status Reason: "
                        + "The instance stopped before it came into service."),
                eq("An instance was started in response to a desired capacity change."),
                eq("Failed"));
    }

    @Test
    void reconcileFailsActiveSsmInvocationsBeforePruningStaleInstance() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        SsmCommandService ssmCommandService = mock(SsmCommandService.class);
        AutoScalingReconciler reconciler = new AutoScalingReconciler(
                asgService, ec2Service, elbV2Service, null, ssmCommandService, mock(AutoScalingNotifications.class));
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-dead", "Pending"));

        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-dead");
        ec2Instance.setState(InstanceState.terminated());
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.describeInstances("us-east-1", List.of("i-dead"), null))
                .thenReturn(List.of(reservation));
        when(ssmCommandService.failActiveInvocationsForInstances("us-east-1", Set.of("i-dead"), "Undeliverable"))
                .thenReturn(1);

        reconciler.reconcile(asg);

        assertEquals(0, asg.getInstances().size());
        verify(ssmCommandService).failActiveInvocationsForInstances("us-east-1", Set.of("i-dead"), "Undeliverable");
    }

    @Test
    void reconcileDeregistersStaleInstanceFromClassicLoadBalancerBeforePruning() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        ElbClassicService elbClassicService = mock(ElbClassicService.class);
        AutoScalingReconciler reconciler = new AutoScalingReconciler(
                asgService, ec2Service, elbV2Service, elbClassicService, null, mock(AutoScalingNotifications.class));
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.setLoadBalancerNames(List.of("classic-lb"));
        asg.getInstances().add(instance("i-dead", "InService"));
        when(ec2Service.instanceContainerLiveness("i-dead")).thenReturn(ContainerLiveness.NOT_RUNNING);

        reconciler.reconcile(asg);

        assertEquals(0, asg.getInstances().size());
        verify(elbClassicService).deregisterInstances(
                eq(asg.getRegion()), eq("classic-lb"), eq(List.of("i-dead")));
    }

    @Test
    void reconcileLeavesTheCapacityOfAnEksManagedGroupToEks() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("eks-workers-1a2b3c4d");
        asg.setEksManaged(true);
        asg.setMinSize(1);
        asg.setMaxSize(3);
        asg.setDesiredCapacity(2);
        asg.setTargetGroupARNs(List.of("node-target-group"));
        AsgInstance node = instance("i-0123456789abcdef0", "InService");
        asg.getInstances().add(node);
        // EC2 does not run the node's container, so the stale check of an ordinary group would drop it.
        when(ec2Service.instanceContainerLiveness("i-0123456789abcdef0")).thenReturn(ContainerLiveness.NOT_RUNNING);

        reconciler.reconcile(asg);

        assertEquals(List.of(node), asg.getInstances());
        assertEquals("InService", node.getLifecycleState());
        assertEquals("Healthy", node.getHealthStatus());
        assertEquals(2, asg.getDesiredCapacity());
        verifyNoInteractions(ec2Service, elbV2Service);
        verify(asgService, never()).reconcileIfPresent(any(), any());
    }

    @Test
    void reconcilePromotesPendingAsgInstanceWhenEc2InstanceIsRunning() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(1);
        asg.getInstances().add(instance("i-pending", "Pending"));

        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-pending");
        ec2Instance.setState(InstanceState.running());
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.describeInstances(asg.getRegion(), List.of("i-pending"), null))
                .thenReturn(List.of(reservation));
        when(ec2Service.instanceContainerLiveness("i-pending")).thenReturn(ContainerLiveness.RUNNING);

        reconciler.reconcile(asg);

        assertEquals("InService", asg.getInstances().getFirst().getLifecycleState());
        assertEquals("Healthy", asg.getInstances().getFirst().getHealthStatus());
        verify(asgService).recordActivity(
                eq(asg.getRegion()),
                eq(asg.getAutoScalingGroupName()),
                eq("Launching a new EC2 instance: i-pending"),
                eq("An instance was started in response to a desired capacity change."),
                eq("Successful"));
        verify(asgService, times(2)).saveAutoScalingGroupIfPresent(asg);
    }

    @Test
    void deletedLaunchTemplateDoesNotAbortTheReconcilePass() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingGroup asg = asgWhoseLaunchTemplateLookupFails(ec2Service,
                new AwsException("InvalidLaunchTemplateName.NotFoundException",
                        "The launch template 'app-lt' does not exist.", 400));
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        when(asgService.saveAutoScalingGroupIfPresent(asg)).thenReturn(true);

        reconciler.reconcile(asg);

        assertEquals(0, asg.getInstances().size());
        verify(asgService).completeInstanceRefreshIfSettled("us-east-1", "app-asg");
    }

    @Test
    void otherLaunchTemplateErrorsSurfaceRatherThanSilentlySkippingScaling() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingGroup asg = asgWhoseLaunchTemplateLookupFails(ec2Service,
                new AwsException("RequestLimitExceeded", "Request limit exceeded.", 503));
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));

        AwsException thrown = assertThrows(AwsException.class, () -> reconciler.reconcile(asg));

        assertEquals("RequestLimitExceeded", thrown.getErrorCode());
    }

    @Test
    void scaleInTerminationFailureKeepsMembershipAndRecordsFailedActivity() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.setTargetGroupARNs(List.of("arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/app/123"));
        asg.getInstances().add(instance("i-keep", "InService"));
        when(ec2Service.instanceContainerLiveness("i-keep")).thenReturn(ContainerLiveness.RUNNING);
        when(ec2Service.terminateInstances("us-east-1", List.of("i-keep")))
                .thenThrow(new AwsException("InsufficientInstanceCapacity", "termination refused", 500));

        reconciler.reconcile(asg);

        assertEquals(1, asg.getInstances().size());
        assertEquals("i-keep", asg.getInstances().getFirst().getInstanceId());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s): [i-keep]"),
                eq("An instance was terminated in response to a desired capacity change."),
                eq("Failed"));
        verify(asgService).completeActivity("activity-1", "Failed", "termination refused");
        verify(elbV2Service, never()).deregisterTargets(
                eq("us-east-1"), eq(asg.getTargetGroupARNs().getFirst()), anyList());
    }

    @Test
    void repeatedTerminationFailureIsRecordedOnce() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        when(asgService.describeScalingActivities("us-east-1", "app-asg"))
                .thenReturn(List.of(failedActivity("Terminating EC2 instance(s): [i-keep]", "termination refused")));
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-keep", "InService"));
        when(ec2Service.instanceContainerLiveness("i-keep")).thenReturn(ContainerLiveness.RUNNING);
        when(ec2Service.terminateInstances("us-east-1", List.of("i-keep")))
                .thenThrow(new AwsException("InsufficientInstanceCapacity", "termination refused", 500));

        reconciler.reconcile(asg);

        verify(asgService, never()).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s): [i-keep]"),
                eq("An instance was terminated in response to a desired capacity change."),
                eq("Failed"));
    }

    @Test
    void scaleInTerminatesAndRemovesTheInstanceOnSuccess() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.setTargetGroupARNs(List.of("arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/app/123"));
        asg.getInstances().add(instance("i-gone", "InService"));
        when(ec2Service.instanceContainerLiveness("i-gone")).thenReturn(ContainerLiveness.RUNNING);

        reconciler.reconcile(asg);

        assertEquals(0, asg.getInstances().size());
        verify(ec2Service).terminateInstances("us-east-1", List.of("i-gone"));
        verify(elbV2Service).deregisterTargets(
                eq("us-east-1"), eq(asg.getTargetGroupARNs().getFirst()), anyList());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s): [i-gone]"),
                eq("An instance was terminated in response to a desired capacity change."),
                eq("Successful"));
    }

    @Test
    void terminatingInstanceTerminationFailureKeepsMembershipAndRecordsFailedActivity() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-term", "Terminating"));
        when(ec2Service.terminateInstances("us-east-1", List.of("i-term")))
                .thenThrow(new AwsException("InsufficientInstanceCapacity", "termination refused", 500));
        when(ec2Service.describeInstances("us-east-1", List.of("i-term"), null))
                .thenReturn(List.of(reservation(runningEc2Instance("i-term"))));

        reconciler.reconcile(asg);

        assertEquals(1, asg.getInstances().size());
        assertEquals("i-term", asg.getInstances().getFirst().getInstanceId());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s) for refresh: [i-term]"),
                eq("An instance refresh requested replacement of active instances."),
                eq("Failed"));
        verify(asgService).completeActivity("activity-1", "Failed", "termination refused");
        verify(asgService, never()).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s) for refresh: [i-term]"),
                eq("An instance refresh requested replacement of active instances."),
                eq("Successful"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Pending", "Terminating"})
    void memberEc2HasNoRecordOfIsPrunedAsStale(String lifecycleState) {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-gone", lifecycleState));
        // Ec2Service answers an id it has no record of with InvalidInstanceID.NotFound, not with an empty list.
        AwsException notFound = new AwsException("InvalidInstanceID.NotFound",
                "The instance ID 'i-gone' does not exist", 400);
        when(ec2Service.describeInstances("us-east-1", List.of("i-gone"), null)).thenThrow(notFound);
        when(ec2Service.terminateInstances("us-east-1", List.of("i-gone"))).thenThrow(notFound);

        reconciler.reconcile(asg);

        assertEquals(0, asg.getInstances().size());
        boolean launching = "Pending".equals(lifecycleState);
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq(launching ? "Launching a new EC2 instance: i-gone  Status Reason: "
                        + "The instance stopped before it came into service."
                        : "Removing stale EC2 instance reference(s): [i-gone]"),
                eq(launching ? "An instance was started in response to a desired capacity change."
                        : "Persisted Auto Scaling state referenced instance containers that are no longer running."),
                eq(launching ? "Failed" : "Successful"));
        verify(asgService, never()).recordActivity(anyString(), anyString(),
                ArgumentMatchers.startsWith("Terminating EC2 instance(s) for refresh"), anyString(), eq("Failed"));
    }

    @Test
    void aTerminatingBatchWithAMemberEc2HasNoRecordOfStillTerminatesTheRest() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-gone", "Terminating"));
        asg.getInstances().add(instance("i-alive", "Terminating"));
        AwsException notFound = new AwsException("InvalidInstanceID.NotFound",
                "The instance ID 'i-gone' does not exist", 400);
        when(ec2Service.describeInstances("us-east-1", List.of("i-gone"), null)).thenThrow(notFound);
        when(ec2Service.describeInstances("us-east-1", List.of("i-alive"), null))
                .thenReturn(List.of(reservation(runningEc2Instance("i-alive"))));
        // Ec2Service terminates a batch in order and stops at the first id it has no record of.
        when(ec2Service.terminateInstances("us-east-1", List.of("i-gone", "i-alive"))).thenThrow(notFound);

        reconciler.reconcile(asg);

        verify(ec2Service).terminateInstances("us-east-1", List.of("i-alive"));
        assertEquals(0, asg.getInstances().size());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s) for refresh: [i-alive]"),
                eq("An instance refresh requested replacement of active instances."),
                eq("Successful"));
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Removing stale EC2 instance reference(s): [i-gone]"),
                anyString(),
                eq("Successful"));
        verify(asgService, never()).recordActivity(anyString(), anyString(), anyString(), anyString(), eq("Failed"));
    }

    @Test
    void terminatingInstanceWithMissingEc2RecordIsPrunedAsStale() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-term", "Terminating"));
        when(ec2Service.terminateInstances("us-east-1", List.of("i-term")))
                .thenThrow(new AwsException("InvalidInstanceID.NotFound", "not found", 400));
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId("i-term");
        ec2Instance.setState(InstanceState.terminated());
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(ec2Instance));
        when(ec2Service.describeInstances("us-east-1", List.of("i-term"), null))
                .thenReturn(List.of(reservation));

        reconciler.reconcile(asg);

        assertEquals(0, asg.getInstances().size());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Removing stale EC2 instance reference(s): [i-term]"),
                eq("Persisted Auto Scaling state referenced instance containers that are no longer running."),
                eq("Successful"));
        verify(asgService, never()).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s) for refresh: [i-term]"),
                eq("An instance refresh requested replacement of active instances."),
                eq("Failed"));
    }

    @Test
    void terminatingStoppedInstanceIsRetriedRatherThanPrunedAsStale() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-term", "Terminating"));
        when(ec2Service.terminateInstances("us-east-1", List.of("i-term")))
                .thenThrow(new AwsException("InsufficientInstanceCapacity", "termination refused", 500));
        when(ec2Service.describeInstances("us-east-1", List.of("i-term"), null))
                .thenReturn(List.of(reservation(ec2Instance("i-term", InstanceState.stopped()))));

        reconciler.reconcile(asg);

        assertEquals(1, asg.getInstances().size());
        assertEquals("Terminating", asg.getInstances().getFirst().getLifecycleState());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s) for refresh: [i-term]"),
                eq("An instance refresh requested replacement of active instances."),
                eq("Failed"));
        verify(asgService, never()).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Removing stale EC2 instance reference(s): [i-term]"),
                anyString(),
                anyString());
    }

    @Test
    void pendingStoppedInstanceIsPrunedAsAFailedLaunch() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-pending", "Pending"));
        when(ec2Service.describeInstances("us-east-1", List.of("i-pending"), null))
                .thenReturn(List.of(reservation(ec2Instance("i-pending", InstanceState.stopped()))));

        reconciler.reconcile(asg);

        assertEquals(0, asg.getInstances().size());
        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Launching a new EC2 instance: i-pending  Status Reason: "
                        + "The instance stopped before it came into service."),
                eq("An instance was started in response to a desired capacity change."),
                eq("Failed"));
    }

    @Test
    void repeatedTerminationFailureIsRecordedOnceWhenOtherActivitiesFollowIt() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        ElbV2Service elbV2Service = mock(ElbV2Service.class);
        when(asgService.describeScalingActivities("us-east-1", "app-asg"))
                .thenReturn(List.of(
                        failedActivity("Terminating EC2 instance(s) for refresh: [i-other]", "termination refused"),
                        failedActivity("Terminating EC2 instance(s): [i-keep]", "termination refused")));
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(asgService, ec2Service, elbV2Service);
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-keep", "InService"));
        when(ec2Service.instanceContainerLiveness("i-keep")).thenReturn(ContainerLiveness.RUNNING);
        when(ec2Service.terminateInstances("us-east-1", List.of("i-keep")))
                .thenThrow(new AwsException("InsufficientInstanceCapacity", "termination refused", 500));

        reconciler.reconcile(asg);

        verify(asgService, never()).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s): [i-keep]"),
                eq("An instance was terminated in response to a desired capacity change."),
                eq("Failed"));
    }

    @Test
    void terminationFailureWithADifferentErrorIsRecordedAgain() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(asgService.describeScalingActivities("us-east-1", "app-asg"))
                .thenReturn(List.of(failedActivity("Terminating EC2 instance(s): [i-keep]", "termination refused")));
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-keep", "InService"));
        when(ec2Service.instanceContainerLiveness("i-keep")).thenReturn(ContainerLiveness.RUNNING);
        when(ec2Service.terminateInstances("us-east-1", List.of("i-keep")))
                .thenThrow(new AwsException("RequestLimitExceeded", "Request limit exceeded.", 503));

        reconciler.reconcile(asg);

        verify(asgService).recordActivity(
                eq("us-east-1"),
                eq("app-asg"),
                eq("Terminating EC2 instance(s): [i-keep]"),
                eq("An instance was terminated in response to a desired capacity change."),
                eq("Failed"));
        verify(asgService).completeActivity("activity-1", "Failed", "Request limit exceeded.");
    }

    @Test
    void failedActivityStatusMessageIsCappedAt255Characters() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-keep", "InService"));
        when(ec2Service.instanceContainerLiveness("i-keep")).thenReturn(ContainerLiveness.RUNNING);
        when(ec2Service.terminateInstances("us-east-1", List.of("i-keep")))
                .thenThrow(new IllegalStateException("x".repeat(300)));

        reconciler.reconcile(asg);

        verify(asgService).completeActivity("activity-1", "Failed", "x".repeat(255));
    }

    @Test
    void failedActivityWithoutAnErrorMessageNamesTheException() {
        AutoScalingService asgService = scalingService();
        Ec2Service ec2Service = mock(Ec2Service.class);
        AutoScalingReconciler reconciler =
                AutoScalingReconcilers.create(asgService, ec2Service, mock(ElbV2Service.class));
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(0);
        asg.getInstances().add(instance("i-keep", "InService"));
        when(ec2Service.instanceContainerLiveness("i-keep")).thenReturn(ContainerLiveness.RUNNING);
        when(ec2Service.terminateInstances("us-east-1", List.of("i-keep")))
                .thenThrow(new IllegalStateException());

        reconciler.reconcile(asg);

        verify(asgService).completeActivity("activity-1", "Failed", "IllegalStateException");
    }

    private static ScalingActivity stubActivityRecording(AutoScalingService asgService) {
        ScalingActivity activity = new ScalingActivity();
        activity.setActivityId("activity-1");
        when(asgService.recordActivity(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(activity);
        return activity;
    }

    private static ScalingActivity failedActivity(String description, String statusMessage) {
        ScalingActivity activity = new ScalingActivity();
        activity.setDescription(description);
        activity.setStatusCode("Failed");
        activity.setStatusMessage(statusMessage);
        return activity;
    }

    private static Instance runningEc2Instance(String instanceId) {
        return ec2Instance(instanceId, InstanceState.running());
    }

    private static Instance ec2Instance(String instanceId, InstanceState state) {
        Instance ec2Instance = new Instance();
        ec2Instance.setInstanceId(instanceId);
        ec2Instance.setState(state);
        return ec2Instance;
    }

    private static Reservation reservation(Instance instance) {
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(instance));
        return reservation;
    }

    private static AutoScalingGroup asgWhoseLaunchTemplateLookupFails(Ec2Service ec2Service,
                                                                      AwsException failure) {
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(1);
        asg.setLaunchTemplateName("app-lt");
        when(ec2Service.describeLaunchTemplates("us-east-1", List.of(), List.of("app-lt"), Map.of()))
                .thenThrow(failure);
        return asg;
    }

    private static AutoScalingGroup launchTemplateAsg() {
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setRegion("us-east-1");
        asg.setAutoScalingGroupName("app-asg");
        asg.setDesiredCapacity(1);
        asg.setLaunchTemplateId("lt-123");
        asg.setLaunchTemplateVersion("1");
        return asg;
    }

    /** Matches the tags of a launch whose template and group add none of their own. */
    private static List<Tag> onlyGroupNameTag(String groupName) {
        return argThat(tags -> tags != null && tags.size() == 1
                && "aws:autoscaling:groupName".equals(tags.getFirst().getKey())
                && groupName.equals(tags.getFirst().getValue()));
    }

    private static void stubLaunchTemplate(Ec2Service ec2Service, String imageId, String instanceType) {
        LaunchTemplate launchTemplate = new LaunchTemplate();
        launchTemplate.setLaunchTemplateId("lt-123");
        LaunchTemplate version = new LaunchTemplate();
        version.setLatestVersionNumber("1");
        version.getData().setImageId(imageId);
        version.getData().setInstanceType(instanceType);
        when(ec2Service.describeLaunchTemplates("us-east-1", List.of("lt-123"), List.of(), Map.of()))
                .thenReturn(List.of(launchTemplate));
        when(ec2Service.describeLaunchTemplateVersions("us-east-1", "lt-123", null, List.of("1")))
                .thenReturn(List.of(version));
    }

    private static AsgInstance instance(String lifecycleState) {
        AsgInstance instance = new AsgInstance();
        instance.setLifecycleState(lifecycleState);
        return instance;
    }

    private static AsgInstance instance(String instanceId, String lifecycleState) {
        AsgInstance instance = instance(lifecycleState);
        instance.setInstanceId(instanceId);
        instance.setHealthStatus("Healthy");
        return instance;
    }

    private static TargetHealth targetHealth(String instanceId) {
        TargetDescription target = new TargetDescription();
        target.setId(instanceId);
        TargetHealth health = new TargetHealth();
        health.setTarget(target);
        return health;
    }
}
