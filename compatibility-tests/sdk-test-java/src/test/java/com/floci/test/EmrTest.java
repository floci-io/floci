package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.services.emr.EmrClient;
import software.amazon.awssdk.services.emr.model.*;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * EMR validated through the real AWS SDK v2 client: run job flow → describe cluster →
 * add step → instance groups → security config → terminate. Verifies the ActionOnFailure
 * legacy alias and the InvalidRequestException not-found shape.
 */
@DisplayName("EMR")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EmrTest {

    private static EmrClient emr;
    private static String clusterId;
    private static String stepId;
    private static String secConfigName;

    @BeforeAll
    static void setup() {
        emr = TestFixtures.emrClient();
        secConfigName = TestFixtures.uniqueName("emr-sec");
    }

    @AfterAll
    static void cleanup() {
        try {
            emr.terminateJobFlows(r -> r.jobFlowIds(clusterId));
        } catch (Exception ignored) {}
        try {
            emr.deleteSecurityConfiguration(r -> r.name(secConfigName));
        } catch (Exception ignored) {}
        emr.close();
    }

    @Test
    @Order(1)
    void runJobFlow() {
        RunJobFlowResponse resp = emr.runJobFlow(r -> r
                .name("floci-emr-sdk")
                .releaseLabel("emr-7.5.0")
                .autoScalingRole("EMR_AutoScaling_DefaultRole")
                .instances(JobFlowInstancesConfig.builder()
                        .keepJobFlowAliveWhenNoSteps(true)
                        .instanceGroups(
                                InstanceGroupConfig.builder().name("master")
                                        .instanceRole(InstanceRoleType.MASTER)
                                        .instanceType("m5.xlarge").instanceCount(1).build(),
                                InstanceGroupConfig.builder().name("core")
                                        .instanceRole(InstanceRoleType.CORE)
                                        .instanceType("m5.xlarge").instanceCount(2).build())
                        .build())
                .steps(StepConfig.builder()
                        .name("initial")
                        .actionOnFailure(ActionOnFailure.TERMINATE_JOB_FLOW)
                        .hadoopJarStep(HadoopJarStepConfig.builder()
                                .jar("command-runner.jar").args("echo", "hi").build())
                        .build()));
        clusterId = resp.jobFlowId();
        assertThat(clusterId).startsWith("j-");
        assertThat(resp.clusterArn()).contains("cluster/" + clusterId);
    }

    @Test
    @Order(2)
    void describeClusterWaiting() {
        DescribeClusterResponse resp = emr.describeCluster(r -> r.clusterId(clusterId));
        Cluster cluster = resp.cluster();
        assertThat(cluster.status().state()).isEqualTo(ClusterState.WAITING);
        assertThat(cluster.releaseLabel()).isEqualTo("emr-7.5.0");
        assertThat(cluster.instanceCollectionType()).isEqualTo(InstanceCollectionType.INSTANCE_GROUP);
        assertThat(cluster.autoTerminate()).isFalse();
    }

    @Test
    @Order(3)
    void listClustersByState() {
        ListClustersResponse resp = emr.listClusters(r -> r.clusterStates(ClusterState.WAITING));
        assertThat(resp.clusters()).anyMatch(c -> c.id().equals(clusterId));
    }

    @Test
    @Order(4)
    void listInstanceGroups() {
        ListInstanceGroupsResponse resp = emr.listInstanceGroups(r -> r.clusterId(clusterId));
        assertThat(resp.instanceGroups()).hasSize(2);
        assertThat(resp.instanceGroups())
                .anyMatch(g -> g.instanceGroupType() == InstanceGroupType.CORE
                        && g.runningInstanceCount() == 2);
    }

    @Test
    @Order(5)
    void listInstances() {
        ListInstancesResponse resp = emr.listInstances(r -> r.clusterId(clusterId));
        assertThat(resp.instances()).hasSize(3);  // 1 master + 2 core
    }

    @Test
    @Order(6)
    void addStepWithLegacyAlias() {
        AddJobFlowStepsResponse resp = emr.addJobFlowSteps(r -> r
                .jobFlowId(clusterId)
                .steps(StepConfig.builder()
                        .name("added")
                        .actionOnFailure(ActionOnFailure.TERMINATE_CLUSTER)
                        .hadoopJarStep(HadoopJarStepConfig.builder()
                                .jar("command-runner.jar").mainClass("org.Main").args("run").build())
                        .build()));
        assertThat(resp.stepIds()).hasSize(1);
        stepId = resp.stepIds().get(0);
    }

    @Test
    @Order(7)
    void describeStepCompleted() {
        DescribeStepResponse resp = emr.describeStep(r -> r.clusterId(clusterId).stepId(stepId));
        assertThat(resp.step().name()).isEqualTo("added");
        assertThat(resp.step().actionOnFailure()).isEqualTo(ActionOnFailure.TERMINATE_CLUSTER);
        assertThat(resp.step().config().mainClass()).isEqualTo("org.Main");
        assertThat(resp.step().status().state()).isEqualTo(StepState.COMPLETED);
    }

    @Test
    @Order(8)
    void listStepsNewestFirst() {
        ListStepsResponse resp = emr.listSteps(r -> r.clusterId(clusterId));
        List<StepSummary> steps = resp.steps();
        assertThat(steps).hasSize(2);
        assertThat(steps.get(0).name()).isEqualTo("added");
    }

    @Test
    @Order(9)
    void setKeepAliveTogglesAutoTerminate() {
        emr.setKeepJobFlowAliveWhenNoSteps(r -> r.jobFlowIds(clusterId).keepJobFlowAliveWhenNoSteps(false));
        Cluster cluster = emr.describeCluster(r -> r.clusterId(clusterId)).cluster();
        assertThat(cluster.autoTerminate()).isTrue();
    }

    @Test
    @Order(10)
    void securityConfigurationRoundTrip() {
        CreateSecurityConfigurationResponse created = emr.createSecurityConfiguration(r -> r
                .name(secConfigName).securityConfiguration("{\"EncryptionConfiguration\":{}}"));
        assertThat(created.name()).isEqualTo(secConfigName);
        assertThat(created.creationDateTime()).isNotNull();

        DescribeSecurityConfigurationResponse described =
                emr.describeSecurityConfiguration(r -> r.name(secConfigName));
        assertThat(described.securityConfiguration()).contains("EncryptionConfiguration");

        emr.deleteSecurityConfiguration(r -> r.name(secConfigName));
    }

    @Test
    @Order(11)
    void managedScalingPolicyRoundTrip() {
        emr.putManagedScalingPolicy(r -> r.clusterId(clusterId)
                .managedScalingPolicy(ManagedScalingPolicy.builder()
                        .computeLimits(ComputeLimits.builder().unitType(ComputeLimitsUnitType.INSTANCES)
                                .minimumCapacityUnits(1).maximumCapacityUnits(5).build())
                        .build()));
        ManagedScalingPolicy policy = emr.getManagedScalingPolicy(r -> r.clusterId(clusterId)).managedScalingPolicy();
        assertThat(policy.computeLimits().unitType()).isEqualTo(ComputeLimitsUnitType.INSTANCES);
        assertThat(policy.computeLimits().maximumCapacityUnits()).isEqualTo(5);

        emr.removeManagedScalingPolicy(r -> r.clusterId(clusterId));
        assertThat(emr.getManagedScalingPolicy(r -> r.clusterId(clusterId)).managedScalingPolicy()).isNull();
    }

    @Test
    @Order(12)
    void autoTerminationPolicyRoundTrip() {
        emr.putAutoTerminationPolicy(r -> r.clusterId(clusterId)
                .autoTerminationPolicy(AutoTerminationPolicy.builder().idleTimeout(3600L).build()));
        assertThat(emr.getAutoTerminationPolicy(r -> r.clusterId(clusterId)).autoTerminationPolicy().idleTimeout())
                .isEqualTo(3600L);

        // AWS answers ValidationException, which the EMR model does not name, so the SDK gives an EmrException.
        assertThatThrownBy(() -> emr.putAutoTerminationPolicy(r -> r.clusterId(clusterId)
                .autoTerminationPolicy(AutoTerminationPolicy.builder().idleTimeout(30L).build())))
                .isInstanceOfSatisfying(EmrException.class,
                        e -> assertThat(e.awsErrorDetails().errorCode()).isEqualTo("ValidationException"));

        emr.removeAutoTerminationPolicy(r -> r.clusterId(clusterId));
        assertThat(emr.getAutoTerminationPolicy(r -> r.clusterId(clusterId)).autoTerminationPolicy()).isNull();
    }

    @Test
    @Order(13)
    void autoScalingPolicyOnCoreGroup() {
        String coreGroupId = emr.listInstanceGroups(r -> r.clusterId(clusterId)).instanceGroups().stream()
                .filter(g -> g.instanceGroupType() == InstanceGroupType.CORE)
                .findFirst().orElseThrow().id();
        PutAutoScalingPolicyResponse resp = emr.putAutoScalingPolicy(r -> r
                .clusterId(clusterId)
                .instanceGroupId(coreGroupId)
                .autoScalingPolicy(AutoScalingPolicy.builder()
                        .constraints(ScalingConstraints.builder().minCapacity(1).maxCapacity(4).build())
                        .rules(ScalingRule.builder()
                                .name("scale-out")
                                .action(ScalingAction.builder()
                                        .simpleScalingPolicyConfiguration(SimpleScalingPolicyConfiguration.builder()
                                                .scalingAdjustment(1).build())
                                        .build())
                                .trigger(ScalingTrigger.builder()
                                        .cloudWatchAlarmDefinition(CloudWatchAlarmDefinition.builder()
                                                .comparisonOperator(ComparisonOperator.LESS_THAN)
                                                .metricName("YARNMemoryAvailablePercentage")
                                                .period(300).threshold(15.0).build())
                                        .build())
                                .build())
                        .build()));
        assertThat(resp.instanceGroupId()).isEqualTo(coreGroupId);
        assertThat(resp.autoScalingPolicy().status().state()).isEqualTo(AutoScalingPolicyState.ATTACHED);

        InstanceGroup core = emr.listInstanceGroups(r -> r.clusterId(clusterId)).instanceGroups().stream()
                .filter(g -> g.id().equals(coreGroupId)).findFirst().orElseThrow();
        assertThat(core.autoScalingPolicy().constraints().maxCapacity()).isEqualTo(4);
        assertThat(core.autoScalingPolicy().rules()).hasSize(1);

        emr.removeAutoScalingPolicy(r -> r.clusterId(clusterId).instanceGroupId(coreGroupId));
        InstanceGroup cleared = emr.listInstanceGroups(r -> r.clusterId(clusterId)).instanceGroups().stream()
                .filter(g -> g.id().equals(coreGroupId)).findFirst().orElseThrow();
        assertThat(cleared.autoScalingPolicy()).isNull();
    }

    @Test
    @Order(14)
    void blockPublicAccessConfigurationRoundTrip() {
        GetBlockPublicAccessConfigurationResponse before = emr.getBlockPublicAccessConfiguration(r -> {});
        assertThat(before.blockPublicAccessConfigurationMetadata().createdByArn()).isNotNull();

        emr.putBlockPublicAccessConfiguration(r -> r.blockPublicAccessConfiguration(
                BlockPublicAccessConfiguration.builder()
                        .blockPublicSecurityGroupRules(true)
                        .permittedPublicSecurityGroupRuleRanges(
                                PortRange.builder().minRange(22).maxRange(22).build(),
                                PortRange.builder().minRange(8443).build())
                        .build()));
        BlockPublicAccessConfiguration after = emr.getBlockPublicAccessConfiguration(r -> {})
                .blockPublicAccessConfiguration();
        assertThat(after.blockPublicSecurityGroupRules()).isTrue();
        assertThat(after.permittedPublicSecurityGroupRuleRanges()).hasSize(2);
    }

    @Test
    @Order(15)
    void modifyInstanceGroupsResizesCore() {
        String coreGroupId = emr.listInstanceGroups(r -> r.clusterId(clusterId)).instanceGroups().stream()
                .filter(g -> g.instanceGroupType() == InstanceGroupType.CORE)
                .findFirst().orElseThrow().id();
        emr.modifyInstanceGroups(r -> r.clusterId(clusterId)
                .instanceGroups(InstanceGroupModifyConfig.builder().instanceGroupId(coreGroupId).instanceCount(4).build()));
        InstanceGroup core = emr.listInstanceGroups(r -> r.clusterId(clusterId)).instanceGroups().stream()
                .filter(g -> g.id().equals(coreGroupId)).findFirst().orElseThrow();
        assertThat(core.requestedInstanceCount()).isEqualTo(4);
        assertThat(core.runningInstanceCount()).isEqualTo(4);
        assertThat(emr.listInstances(r -> r.clusterId(clusterId)).instances()).hasSize(5);  // 1 master + 4 core
    }

    @Test
    @Order(16)
    void bootstrapActionsAndFleetResize() {
        String fleetClusterId = emr.runJobFlow(r -> r
                .name("floci-emr-sdk-fleet")
                .releaseLabel("emr-7.5.0")
                .bootstrapActions(BootstrapActionConfig.builder()
                        .name("install")
                        .scriptBootstrapAction(ScriptBootstrapActionConfig.builder()
                                .path("s3://bucket/install.sh").args("--fast").build())
                        .build())
                .instances(JobFlowInstancesConfig.builder()
                        .keepJobFlowAliveWhenNoSteps(true)
                        .instanceFleets(
                                InstanceFleetConfig.builder().instanceFleetType(InstanceFleetType.MASTER)
                                        .targetOnDemandCapacity(1)
                                        .instanceTypeConfigs(InstanceTypeConfig.builder().instanceType("m5.xlarge").build())
                                        .build(),
                                InstanceFleetConfig.builder().instanceFleetType(InstanceFleetType.CORE)
                                        .targetOnDemandCapacity(2)
                                        .instanceTypeConfigs(InstanceTypeConfig.builder().instanceType("m5.xlarge").build())
                                        .build())
                        .build()))
                .jobFlowId();
        try {
            List<Command> actions = emr.listBootstrapActions(r -> r.clusterId(fleetClusterId)).bootstrapActions();
            assertThat(actions).hasSize(1);
            assertThat(actions.get(0).scriptPath()).isEqualTo("s3://bucket/install.sh");
            assertThat(actions.get(0).args()).containsExactly("--fast");

            String coreFleetId = emr.listInstanceFleets(r -> r.clusterId(fleetClusterId)).instanceFleets().stream()
                    .filter(f -> f.instanceFleetType() == InstanceFleetType.CORE)
                    .findFirst().orElseThrow().id();
            emr.modifyInstanceFleet(r -> r.clusterId(fleetClusterId).instanceFleet(InstanceFleetModifyConfig.builder()
                    .instanceFleetId(coreFleetId).targetOnDemandCapacity(5).build()));
            InstanceFleet core = emr.listInstanceFleets(r -> r.clusterId(fleetClusterId)).instanceFleets().stream()
                    .filter(f -> f.id().equals(coreFleetId)).findFirst().orElseThrow();
            assertThat(core.targetOnDemandCapacity()).isEqualTo(5);
            assertThat(core.provisionedOnDemandCapacity()).isEqualTo(5);
        } finally {
            emr.terminateJobFlows(r -> r.jobFlowIds(fleetClusterId));
        }
    }

    @Test
    @Order(20)
    void terminate() {
        emr.terminateJobFlows(r -> r.jobFlowIds(clusterId));
        Cluster cluster = emr.describeCluster(r -> r.clusterId(clusterId)).cluster();
        assertThat(cluster.status().state()).isEqualTo(ClusterState.TERMINATED);
        assertThat(cluster.status().stateChangeReason().code())
                .isEqualTo(ClusterStateChangeReasonCode.USER_REQUEST);
    }

    @Test
    @Order(21)
    void describeUnknownClusterThrowsInvalidRequest() {
        assertThatThrownBy(() -> emr.describeCluster(r -> r.clusterId("j-DOESNOTEXIST0")))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    @Order(22)
    void releaseCatalogue() {
        assertThat(emr.listReleaseLabels(r -> r.filters(f -> f.prefix("emr-7"))).releaseLabels())
                .startsWith("emr-7.14.0", "emr-7.13.0")
                .hasSize(15);
        assertThat(emr.listReleaseLabels(r -> r.filters(f -> f.prefix("emr-spark"))).releaseLabels())
                .containsExactly("emr-spark-8.0.0", "emr-spark-8.1.0", "emr-spark-8.2.0");
        DescribeReleaseLabelResponse release = emr.describeReleaseLabel(r -> r.releaseLabel("emr-6.15.0"));
        assertThat(release.applications())
                .anySatisfy(a -> {
                    assertThat(a.name()).isEqualTo("Spark");
                    assertThat(a.version()).isEqualTo("3.4.1");
                });
        assertThat(release.availableOSReleases()).isNotEmpty();
        assertThat(emr.listSupportedInstanceTypes(r -> r.releaseLabel("emr-7.5.0")).supportedInstanceTypes())
                .anySatisfy(t -> {
                    assertThat(t.type()).isEqualTo("r5.xlarge");
                    assertThat(t.vcpu()).isEqualTo(4);
                    assertThat(t.memoryGB()).isEqualTo(32f);
                });
        assertThatThrownBy(() -> emr.listSupportedInstanceTypes(r -> r.releaseLabel("emr-1.0.0")))
                .isInstanceOf(InvalidRequestException.class);
    }
}
