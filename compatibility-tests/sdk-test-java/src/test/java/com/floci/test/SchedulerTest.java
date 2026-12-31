package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.*;
import software.amazon.awssdk.services.scheduler.model.RetryPolicy;
import software.amazon.awssdk.services.scheduler.model.Tag;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

@DisplayName("EventBridge Scheduler")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SchedulerTest {

    private static SchedulerClient scheduler;
    private static final String GROUP_NAME = "test-schedule-group";
    private static final String SCHEDULE_NAME = "test-schedule";

    @BeforeAll
    static void setup() {
        scheduler = TestFixtures.schedulerClient();
    }

    @AfterAll
    static void cleanup() {
        if (scheduler != null) {
            try {
                scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                        .name(SCHEDULE_NAME).build());
            } catch (Exception ignored) {}
            try {
                scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                        .name("dlc-schedule").build());
            } catch (Exception ignored) {}
            try {
                scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                        .name("rp-schedule").build());
            } catch (Exception ignored) {}
            try {
                scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                        .name("dated-schedule").build());
            } catch (Exception ignored) {}
            try {
                scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                        .name("ecs-schedule").build());
            } catch (Exception ignored) {}
            try {
                scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                        .name("grouped-schedule").groupName(GROUP_NAME).build());
            } catch (Exception ignored) {}
            try {
                scheduler.deleteScheduleGroup(DeleteScheduleGroupRequest.builder()
                        .name(GROUP_NAME).build());
            } catch (Exception ignored) {}
            scheduler.close();
        }
    }

    @Test
    @Order(1)
    @DisplayName("CreateScheduleGroup - create group")
    void createScheduleGroup() {
        CreateScheduleGroupResponse resp = scheduler.createScheduleGroup(
                CreateScheduleGroupRequest.builder()
                        .name(GROUP_NAME)
                        .build());

        assertThat(resp.scheduleGroupArn()).isNotNull().contains(GROUP_NAME);
    }

    @Test
    @Order(2)
    @DisplayName("GetScheduleGroup - get created group")
    void getScheduleGroup() {
        GetScheduleGroupResponse resp = scheduler.getScheduleGroup(
                GetScheduleGroupRequest.builder()
                        .name(GROUP_NAME)
                        .build());

        assertThat(resp.name()).isEqualTo(GROUP_NAME);
        assertThat(resp.arn()).isNotNull().contains(GROUP_NAME);
        assertThat(resp.state()).isEqualTo(ScheduleGroupState.ACTIVE);
        assertThat(resp.creationDate()).isNotNull();
    }

    @Test
    @Order(3)
    @DisplayName("ListScheduleGroups - created group is present")
    void listScheduleGroupsContainsGroup() {
        ListScheduleGroupsResponse resp = scheduler.listScheduleGroups(
                ListScheduleGroupsRequest.builder().build());

        boolean found = resp.scheduleGroups().stream()
                .anyMatch(g -> GROUP_NAME.equals(g.name()));
        assertThat(found).isTrue();
    }

    @Test
    @Order(4)
    @DisplayName("ListScheduleGroups - namePrefix filter works")
    void listScheduleGroupsNamePrefixFilter() {
        ListScheduleGroupsResponse resp = scheduler.listScheduleGroups(
                ListScheduleGroupsRequest.builder()
                        .namePrefix("test-schedule")
                        .build());

        assertThat(resp.scheduleGroups()).isNotEmpty();
        assertThat(resp.scheduleGroups()).allMatch(g -> g.name().startsWith("test-schedule"));
    }

    @Test
    @Order(5)
    @DisplayName("CreateScheduleGroup - duplicate returns ConflictException")
    void createScheduleGroupDuplicate() {
        assertThatThrownBy(() -> scheduler.createScheduleGroup(
                CreateScheduleGroupRequest.builder()
                        .name(GROUP_NAME)
                        .build()))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    @Order(6)
    @DisplayName("GetScheduleGroup - non-existent returns ResourceNotFoundException")
    void getScheduleGroupNotFound() {
        assertThatThrownBy(() -> scheduler.getScheduleGroup(
                GetScheduleGroupRequest.builder()
                        .name("does-not-exist-group")
                        .build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    // ──────────────────────────── Schedule CRUD ────────────────────────────

    @Test
    @Order(10)
    @DisplayName("CreateSchedule - create in default group")
    void createSchedule() {
        CreateScheduleResponse resp = scheduler.createSchedule(CreateScheduleRequest.builder()
                .name(SCHEDULE_NAME)
                .scheduleExpression("rate(1 hour)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .target(Target.builder()
                        .arn(TestFixtures.arn("lambda", "000000000000", "function:my-func"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/scheduler-role"))
                        .build())
                .build());

        assertThat(resp.scheduleArn()).isNotNull().contains(SCHEDULE_NAME);
    }

    @Test
    @Order(11)
    @DisplayName("CreateSchedule - create in custom group")
    void createScheduleInGroup() {
        // Re-create the group (was tested above but may have been deleted)
        try {
            scheduler.createScheduleGroup(CreateScheduleGroupRequest.builder()
                    .name(GROUP_NAME).build());
        } catch (ConflictException ignored) {}

        CreateScheduleResponse resp = scheduler.createSchedule(CreateScheduleRequest.builder()
                .name("grouped-schedule")
                .groupName(GROUP_NAME)
                .scheduleExpression("rate(5 minutes)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder()
                        .mode(FlexibleTimeWindowMode.FLEXIBLE)
                        .maximumWindowInMinutes(10)
                        .build())
                .target(Target.builder()
                        .arn(TestFixtures.arn("sqs", "000000000000", "my-queue"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r"))
                        .input("{\"key\":\"value\"}")
                        .build())
                .state(ScheduleState.DISABLED)
                .description("test schedule in group")
                .build());

        assertThat(resp.scheduleArn()).isNotNull().contains(GROUP_NAME);
    }

    @Test
    @Order(12)
    @DisplayName("CreateSchedule - duplicate returns ConflictException")
    void createScheduleDuplicate() {
        assertThatThrownBy(() -> scheduler.createSchedule(CreateScheduleRequest.builder()
                .name(SCHEDULE_NAME)
                .scheduleExpression("rate(1 hour)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .target(Target.builder().arn(TestFixtures.arn("sqs", "000000000000", "my-queue"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r")).build())
                .build()))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    @Order(13)
    @DisplayName("GetSchedule - get created schedule")
    void getSchedule() {
        GetScheduleResponse resp = scheduler.getSchedule(GetScheduleRequest.builder()
                .name(SCHEDULE_NAME)
                .build());

        assertThat(resp.name()).isEqualTo(SCHEDULE_NAME);
        assertThat(resp.groupName()).isEqualTo("default");
        assertThat(resp.state()).isEqualTo(ScheduleState.ENABLED);
        assertThat(resp.scheduleExpression()).isEqualTo("rate(1 hour)");
        assertThat(resp.flexibleTimeWindow().mode()).isEqualTo(FlexibleTimeWindowMode.OFF);
        assertThat(resp.target().arn()).contains("function:my-func");
        assertThat(resp.scheduleExpressionTimezone()).isEqualTo("UTC");
        assertThat(resp.actionAfterCompletion()).isEqualTo(ActionAfterCompletion.NONE);
        assertThat(resp.target().retryPolicy().maximumEventAgeInSeconds()).isEqualTo(86400);
        assertThat(resp.target().retryPolicy().maximumRetryAttempts()).isEqualTo(185);
        assertThat(resp.creationDate()).isNotNull();
        assertThat(resp.lastModificationDate()).isNotNull();
    }

    @Test
    @Order(14)
    @DisplayName("GetSchedule - in custom group")
    void getScheduleInGroup() {
        GetScheduleResponse resp = scheduler.getSchedule(GetScheduleRequest.builder()
                .name("grouped-schedule")
                .groupName(GROUP_NAME)
                .build());

        assertThat(resp.name()).isEqualTo("grouped-schedule");
        assertThat(resp.groupName()).isEqualTo(GROUP_NAME);
        assertThat(resp.state()).isEqualTo(ScheduleState.DISABLED);
        assertThat(resp.description()).isEqualTo("test schedule in group");
    }

    @Test
    @Order(15)
    @DisplayName("GetSchedule - non-existent returns ResourceNotFoundException")
    void getScheduleNotFound() {
        assertThatThrownBy(() -> scheduler.getSchedule(GetScheduleRequest.builder()
                .name("does-not-exist-schedule")
                .build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(16)
    @DisplayName("ListSchedules - no group returns all schedules across groups")
    void listSchedules() {
        ListSchedulesResponse resp = scheduler.listSchedules(ListSchedulesRequest.builder().build());

        boolean foundDefault = resp.schedules().stream()
                .anyMatch(s -> SCHEDULE_NAME.equals(s.name()));
        assertThat(foundDefault).isTrue();
        boolean foundGrouped = resp.schedules().stream()
                .anyMatch(s -> "grouped-schedule".equals(s.name()));
        assertThat(foundGrouped).isTrue();
    }

    @Test
    @Order(17)
    @DisplayName("ListSchedules - filter by group")
    void listSchedulesInGroup() {
        ListSchedulesResponse resp = scheduler.listSchedules(ListSchedulesRequest.builder()
                .groupName(GROUP_NAME)
                .build());

        assertThat(resp.schedules()).isNotEmpty();
        boolean found = resp.schedules().stream()
                .anyMatch(s -> "grouped-schedule".equals(s.name()));
        assertThat(found).isTrue();
        // Should NOT contain schedules from default group
        boolean hasDefault = resp.schedules().stream()
                .anyMatch(s -> SCHEDULE_NAME.equals(s.name()));
        assertThat(hasDefault).isFalse();
    }

    @Test
    @Order(18)
    @DisplayName("CreateSchedule - with DeadLetterConfig")
    void createScheduleWithDeadLetterConfig() {
        CreateScheduleResponse resp = scheduler.createSchedule(CreateScheduleRequest.builder()
                .name("dlc-schedule")
                .scheduleExpression("rate(10 minutes)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .target(Target.builder()
                        .arn(TestFixtures.arn("lambda", "000000000000", "function:dlc-func"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r"))
                        .deadLetterConfig(DeadLetterConfig.builder()
                                .arn(TestFixtures.arn("sqs", "000000000000", "my-dlq"))
                                .build())
                        .build())
                .build());

        assertThat(resp.scheduleArn()).isNotNull().contains("dlc-schedule");

        GetScheduleResponse get = scheduler.getSchedule(GetScheduleRequest.builder()
                .name("dlc-schedule").build());
        assertThat(get.target().deadLetterConfig()).isNotNull();
        assertThat(get.target().deadLetterConfig().arn())
                .isEqualTo(TestFixtures.arn("sqs", "000000000000", "my-dlq"));

        // Cleanup
        scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                .name("dlc-schedule").build());
    }

    @Test
    @Order(18)
    @DisplayName("CreateSchedule - with KinesisParameters")
    void createScheduleWithKinesisParameters() {
        scheduler.createSchedule(CreateScheduleRequest.builder()
                .name("kinesis-schedule")
                .scheduleExpression("rate(10 minutes)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .target(Target.builder()
                        .arn(TestFixtures.arn("kinesis", "000000000000", "stream/orders"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r"))
                        .kinesisParameters(KinesisParameters.builder().partitionKey("order-1").build())
                        .build())
                .build());

        try {
            GetScheduleResponse get = scheduler.getSchedule(GetScheduleRequest.builder()
                    .name("kinesis-schedule").build());
            assertThat(get.target().kinesisParameters().partitionKey()).isEqualTo("order-1");
        } finally {
            scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                    .name("kinesis-schedule").build());
        }
    }

    @Test
    @Order(27)
    @DisplayName("CreateSchedule - with the EventBridge V2 bus parameters")
    void createScheduleWithEventBridgeV2Parameters() {
        Target target = Target.builder()
                .arn(TestFixtures.arn("events", "000000000000", "event-busv2/b/a1b2c3d4e5f6g7h8i9j0k1l2m"))
                .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r"))
                .input("{}")
                .build();
        scheduler.createSchedule(r -> r.name("v2-bus-schedule")
                .scheduleExpression("rate(10 minutes)")
                .flexibleTimeWindow(w -> w.mode(FlexibleTimeWindowMode.OFF))
                .target(target.toBuilder()
                        .eventBridgePutEventsV2Parameters(p -> p.detailType("run").source("my.app")).build()));

        try {
            Target events = scheduler.getSchedule(r -> r.name("v2-bus-schedule")).target();
            assertThat(events.eventBridgePutEventsV2Parameters().detailType()).isEqualTo("run");
            assertThat(events.eventBridgePutEventsV2Parameters().source()).isEqualTo("my.app");

            scheduler.updateSchedule(r -> r.name("v2-bus-schedule")
                    .scheduleExpression("rate(10 minutes)")
                    .flexibleTimeWindow(w -> w.mode(FlexibleTimeWindowMode.OFF))
                    .target(target.toBuilder()
                            .eventBridgePutRawEventsParameters(p -> p.metadata(Map.of("app", "shop"))).build()));
            Target raw = scheduler.getSchedule(r -> r.name("v2-bus-schedule")).target();
            assertThat(raw.eventBridgePutRawEventsParameters().metadata()).containsExactly(Map.entry("app", "shop"));
        } finally {
            scheduler.deleteSchedule(r -> r.name("v2-bus-schedule"));
        }
    }

    @Test
    @Order(19)
    @DisplayName("CreateSchedule - with RetryPolicy")
    void createScheduleWithRetryPolicy() {
        CreateScheduleResponse resp = scheduler.createSchedule(CreateScheduleRequest.builder()
                .name("rp-schedule")
                .scheduleExpression("rate(10 minutes)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .target(Target.builder()
                        .arn(TestFixtures.arn("lambda", "000000000000", "function:rp-func"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r"))
                        .retryPolicy(RetryPolicy.builder()
                                .maximumEventAgeInSeconds(3600)
                                .maximumRetryAttempts(5)
                                .build())
                        .build())
                .build());

        assertThat(resp.scheduleArn()).isNotNull().contains("rp-schedule");

        GetScheduleResponse get = scheduler.getSchedule(GetScheduleRequest.builder()
                .name("rp-schedule").build());
        assertThat(get.target().retryPolicy()).isNotNull();
        assertThat(get.target().retryPolicy().maximumEventAgeInSeconds()).isEqualTo(3600);
        assertThat(get.target().retryPolicy().maximumRetryAttempts()).isEqualTo(5);

        // Cleanup
        scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                .name("rp-schedule").build());
    }

    @Test
    @Order(20)
    @DisplayName("CreateSchedule - with ECS target parameters")
    void createScheduleWithEcsParameters() {
        CreateScheduleResponse resp = scheduler.createSchedule(CreateScheduleRequest.builder()
                .name("ecs-schedule")
                .scheduleExpression("rate(1 day)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .state(ScheduleState.DISABLED)
                .target(Target.builder()
                        .arn(TestFixtures.arn("ecs", "000000000000", "cluster/proof"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/scheduler-role"))
                        .ecsParameters(EcsParameters.builder()
                                .capacityProviderStrategy(CapacityProviderStrategyItem.builder()
                                        .capacityProvider("FARGATE")
                                        .base(0)
                                        .weight(1)
                                        .build())
                                .enableECSManagedTags(true)
                                .enableExecuteCommand(true)
                                .group("batch-group")
                                .taskDefinitionArn(TestFixtures.arn("ecs", "000000000000", "task-definition/proof:1"))
                                .launchType(LaunchType.FARGATE)
                                .placementConstraints(PlacementConstraint.builder()
                                        .type(PlacementConstraintType.DISTINCT_INSTANCE)
                                        .build())
                                .placementStrategy(PlacementStrategy.builder()
                                        .type(PlacementStrategyType.SPREAD)
                                        .field("attribute:ecs.availability-zone")
                                        .build())
                                .platformVersion("1.4.0")
                                .propagateTags(PropagateTags.TASK_DEFINITION)
                                .referenceId("ref-123")
                                .tags(Map.of("Key", "env", "Value", "test"))
                                .taskCount(1)
                                .networkConfiguration(NetworkConfiguration.builder()
                                        .awsvpcConfiguration(AwsVpcConfiguration.builder()
                                                .subnets("subnet-a")
                                                .securityGroups("sg-a")
                                                .assignPublicIp(AssignPublicIp.DISABLED)
                                                .build())
                                        .build())
                                .build())
                        .build())
                .build());

        assertThat(resp.scheduleArn()).isNotNull().contains("ecs-schedule");

        GetScheduleResponse get = scheduler.getSchedule(GetScheduleRequest.builder()
                .name("ecs-schedule").build());
        assertThat(get.target().ecsParameters().taskDefinitionArn())
                .isEqualTo(TestFixtures.arn("ecs", "000000000000", "task-definition/proof:1"));
        assertThat(get.target().ecsParameters().capacityProviderStrategy()).hasSize(1);
        assertThat(get.target().ecsParameters().capacityProviderStrategy().get(0).capacityProvider()).isEqualTo("FARGATE");
        assertThat(get.target().ecsParameters().enableECSManagedTags()).isTrue();
        assertThat(get.target().ecsParameters().enableExecuteCommand()).isTrue();
        assertThat(get.target().ecsParameters().group()).isEqualTo("batch-group");
        assertThat(get.target().ecsParameters().launchType()).isEqualTo(LaunchType.FARGATE);
        assertThat(get.target().ecsParameters().placementConstraints()).hasSize(1);
        assertThat(get.target().ecsParameters().placementConstraints().get(0).type())
                .isEqualTo(PlacementConstraintType.DISTINCT_INSTANCE);
        assertThat(get.target().ecsParameters().placementStrategy()).hasSize(1);
        assertThat(get.target().ecsParameters().placementStrategy().get(0).type())
                .isEqualTo(PlacementStrategyType.SPREAD);
        assertThat(get.target().ecsParameters().platformVersion()).isEqualTo("1.4.0");
        assertThat(get.target().ecsParameters().propagateTags()).isEqualTo(PropagateTags.TASK_DEFINITION);
        assertThat(get.target().ecsParameters().referenceId()).isEqualTo("ref-123");
        assertThat(get.target().ecsParameters().tags()).containsExactly(Map.of("Key", "env", "Value", "test"));
        assertThat(get.target().ecsParameters().taskCount()).isEqualTo(1);
        assertThat(get.target().ecsParameters().networkConfiguration().awsvpcConfiguration().subnets())
                .containsExactly("subnet-a");
        assertThat(get.target().ecsParameters().networkConfiguration().awsvpcConfiguration().securityGroups())
                .containsExactly("sg-a");
        assertThat(get.target().ecsParameters().networkConfiguration().awsvpcConfiguration().assignPublicIp())
                .isEqualTo(AssignPublicIp.DISABLED);

        scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                .name("ecs-schedule").build());
    }

    @Test
    @Order(21)
    @DisplayName("CreateSchedule - with StartDate and EndDate")
    void createScheduleWithStartAndEndDate() {
        Instant start = Instant.parse("2026-06-01T00:00:00Z");
        Instant end = Instant.parse("2026-12-31T23:59:59Z");

        CreateScheduleResponse resp = scheduler.createSchedule(CreateScheduleRequest.builder()
                .name("dated-schedule")
                .scheduleExpression("rate(1 hour)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .target(Target.builder()
                        .arn(TestFixtures.arn("lambda", "000000000000", "function:dated-func"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r"))
                        .build())
                .startDate(start)
                .endDate(end)
                .build());

        assertThat(resp.scheduleArn()).isNotNull().contains("dated-schedule");

        GetScheduleResponse get = scheduler.getSchedule(GetScheduleRequest.builder()
                .name("dated-schedule").build());
        assertThat(get.startDate()).isNotNull();
        assertThat(get.startDate().getEpochSecond()).isEqualTo(start.getEpochSecond());
        assertThat(get.endDate()).isNotNull();
        assertThat(get.endDate().getEpochSecond()).isEqualTo(end.getEpochSecond());

        // Cleanup
        scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                .name("dated-schedule").build());
    }

    @Test
    @Order(21)
    @DisplayName("UpdateSchedule - update expression and state")
    void updateSchedule() {
        UpdateScheduleResponse resp = scheduler.updateSchedule(UpdateScheduleRequest.builder()
                .name(SCHEDULE_NAME)
                .scheduleExpression("rate(30 minutes)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder()
                        .mode(FlexibleTimeWindowMode.FLEXIBLE)
                        .maximumWindowInMinutes(5)
                        .build())
                .target(Target.builder()
                        .arn(TestFixtures.arn("lambda", "000000000000", "function:updated-func"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/updated-role"))
                        .build())
                .state(ScheduleState.DISABLED)
                .description("updated description")
                .build());

        assertThat(resp.scheduleArn()).isNotNull().contains(SCHEDULE_NAME);

        // Verify the update
        GetScheduleResponse get = scheduler.getSchedule(GetScheduleRequest.builder()
                .name(SCHEDULE_NAME).build());
        assertThat(get.scheduleExpression()).isEqualTo("rate(30 minutes)");
        assertThat(get.state()).isEqualTo(ScheduleState.DISABLED);
        assertThat(get.description()).isEqualTo("updated description");
        assertThat(get.flexibleTimeWindow().mode()).isEqualTo(FlexibleTimeWindowMode.FLEXIBLE);
        assertThat(get.flexibleTimeWindow().maximumWindowInMinutes()).isEqualTo(5);
    }

    @Test
    @Order(22)
    @DisplayName("UpdateSchedule - non-existent returns ResourceNotFoundException")
    void updateScheduleNotFound() {
        assertThatThrownBy(() -> scheduler.updateSchedule(UpdateScheduleRequest.builder()
                .name("does-not-exist-schedule")
                .scheduleExpression("rate(1 hour)")
                .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                .target(Target.builder().arn(TestFixtures.arn("sqs", "000000000000", "my-queue"))
                        .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/r")).build())
                .build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(23)
    @DisplayName("DeleteSchedule - delete schedule")
    void deleteSchedule() {
        scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                .name(SCHEDULE_NAME)
                .build());

        assertThatThrownBy(() -> scheduler.getSchedule(GetScheduleRequest.builder()
                .name(SCHEDULE_NAME).build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(24)
    @DisplayName("DeleteSchedule - non-existent returns ResourceNotFoundException")
    void deleteScheduleNotFound() {
        assertThatThrownBy(() -> scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                .name("does-not-exist-schedule")
                .build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(25)
    @DisplayName("DeleteSchedule - delete schedule in group")
    void deleteScheduleInGroup() {
        scheduler.deleteSchedule(DeleteScheduleRequest.builder()
                .name("grouped-schedule")
                .groupName(GROUP_NAME)
                .build());

        assertThatThrownBy(() -> scheduler.getSchedule(GetScheduleRequest.builder()
                .name("grouped-schedule")
                .groupName(GROUP_NAME)
                .build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(26)
    @DisplayName("DeleteScheduleGroup - cleanup test group")
    void deleteScheduleGroupCleanup() {
        scheduler.deleteScheduleGroup(DeleteScheduleGroupRequest.builder()
                .name(GROUP_NAME)
                .build());

        assertThatThrownBy(() -> scheduler.getScheduleGroup(
                GetScheduleGroupRequest.builder()
                        .name(GROUP_NAME)
                        .build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    // ──────────────────────────── Tagging ────────────────────────────

    @Test
    @Order(30)
    @DisplayName("TagResource / ListTagsForResource / UntagResource - schedule group")
    void tagAndUntagScheduleGroup() {
        String tagGroup = "tag-test-group";
        try {
            scheduler.createScheduleGroup(CreateScheduleGroupRequest.builder()
                    .name(tagGroup)
                    .tags(Tag.builder().key("env").value("dev").build())
                    .build());

            String arn = scheduler.getScheduleGroup(GetScheduleGroupRequest.builder()
                    .name(tagGroup).build()).arn();

            ListTagsForResourceResponse listed = scheduler.listTagsForResource(
                    ListTagsForResourceRequest.builder().resourceArn(arn).build());
            assertThat(listed.tags())
                    .extracting(Tag::key, Tag::value)
                    .containsExactlyInAnyOrder(tuple("env", "dev"));

            scheduler.tagResource(TagResourceRequest.builder()
                    .resourceArn(arn)
                    .tags(
                            Tag.builder().key("owner").value("Alice").build(),
                            Tag.builder().key("env").value("staging").build())
                    .build());

            assertThat(scheduler.listTagsForResource(
                    ListTagsForResourceRequest.builder().resourceArn(arn).build()).tags())
                    .extracting(Tag::key, Tag::value)
                    .containsExactlyInAnyOrder(
                            tuple("env", "staging"),
                            tuple("owner", "Alice"));

            scheduler.untagResource(UntagResourceRequest.builder()
                    .resourceArn(arn)
                    .tagKeys("owner", "env")
                    .build());

            assertThat(scheduler.listTagsForResource(
                    ListTagsForResourceRequest.builder().resourceArn(arn).build()).tags())
                    .isEmpty();
        } finally {
            try {
                scheduler.deleteScheduleGroup(DeleteScheduleGroupRequest.builder()
                        .name(tagGroup).build());
            } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(31)
    @DisplayName("ListScheduleGroups / ListSchedules - paginators follow NextToken")
    void listOperationsPaginate() {
        String prefix = "sdk-paging-" + System.currentTimeMillis();
        String groupA = prefix + "-a";
        String groupB = prefix + "-b";
        try {
            for (String group : new String[]{groupA, groupB}) {
                scheduler.createScheduleGroup(CreateScheduleGroupRequest.builder().name(group).build());
            }
            for (String name : new String[]{"s-1", "s-2"}) {
                scheduler.createSchedule(CreateScheduleRequest.builder()
                        .name(name)
                        .groupName(groupA)
                        .scheduleExpression("rate(1 hour)")
                        .flexibleTimeWindow(FlexibleTimeWindow.builder().mode(FlexibleTimeWindowMode.OFF).build())
                        .target(Target.builder()
                                .arn(TestFixtures.arn("sqs", "000000000000", "queue"))
                                .roleArn(TestFixtures.globalArn("iam", "000000000000", "role/scheduler-role"))
                                .build())
                        .build());
            }

            ListScheduleGroupsResponse firstGroups = scheduler.listScheduleGroups(
                    ListScheduleGroupsRequest.builder().namePrefix(prefix).maxResults(1).build());
            assertThat(firstGroups.scheduleGroups()).extracting(ScheduleGroupSummary::name).containsExactly(groupA);
            assertThat(firstGroups.nextToken()).isNotNull();

            assertThat(scheduler.listScheduleGroupsPaginator(
                    ListScheduleGroupsRequest.builder().namePrefix(prefix).maxResults(1).build())
                    .scheduleGroups())
                    .extracting(ScheduleGroupSummary::name)
                    .containsExactly(groupA, groupB);

            assertThat(scheduler.listSchedulesPaginator(
                    ListSchedulesRequest.builder().groupName(groupA).maxResults(1).build())
                    .schedules())
                    .extracting(ScheduleSummary::name)
                    .containsExactly("s-1", "s-2");

            assertThatThrownBy(() -> scheduler.listSchedules(
                    ListSchedulesRequest.builder().nextToken("bogus-token").build()))
                    .isInstanceOf(ValidationException.class);
        } finally {
            for (String name : new String[]{"s-1", "s-2"}) {
                try {
                    scheduler.deleteSchedule(DeleteScheduleRequest.builder().name(name).groupName(groupA).build());
                } catch (Exception ignored) {
                    // Best-effort cleanup: the schedule is absent when the test failed before creating it,
                    // and a cleanup error must not mask that original failure.
                }
            }
            for (String group : new String[]{groupA, groupB}) {
                try {
                    scheduler.deleteScheduleGroup(DeleteScheduleGroupRequest.builder().name(group).build());
                } catch (Exception ignored) {
                    // Best-effort cleanup, as above: the group may never have been created.
                }
            }
        }
    }
}
