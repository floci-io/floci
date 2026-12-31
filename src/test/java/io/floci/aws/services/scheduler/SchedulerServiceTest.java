package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.KinesisParameters;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.SageMakerPipelineParameters;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleGroup;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.testing.TestTime;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.newRequest;
import static org.junit.jupiter.api.Assertions.*;

class SchedulerServiceTest {

    private static final String REGION = "us-east-1";
    private static final String TARGET_ARN = "arn:aws:sqs:us-east-1:000000000000:q";
    private static final String OTHER_TARGET_ARN = "arn:aws:sqs:us-east-1:000000000000:q2";

    private SchedulerService service;

    @BeforeEach
    void setUp() {
        service = new SchedulerService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000")
        );
    }

    private static SchedulerService serviceWithClock(TestTime time) {
        return new SchedulerService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), time.clock());
    }


    private Schedule createRateSchedule(SchedulerService schedulers, String name) {
        return schedulers.createSchedule(newRequest(name, null, "rate(1 hour)", new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)), REGION);
    }

    @Test
    void aRecordedFireIsKeptByAnUpdate() {
        Schedule created = createRateSchedule(service, "fired");
        Instant firedAt = Instant.parse("2026-04-21T12:00:00Z");

        service.recordFire(created, REGION, firedAt);
        service.updateSchedule(newRequest("fired", null, "rate(2 hours)", new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)), REGION);

        assertEquals(firedAt, service.getSchedule("fired", null, REGION).getLastFiredAt());
    }

    // Catches: the dispatcher's record of a fire bringing back a schedule deleted while it fired, or
    // marking a new schedule created under the same name as already fired.
    @Test
    void aFireIsNotRecordedOnADeletedOrRecreatedSchedule() {
        Schedule created = createRateSchedule(service, "gone");
        service.deleteSchedule("gone", null, REGION);

        service.recordFire(created, REGION, Instant.parse("2026-04-21T12:00:00Z"));
        assertThrows(AwsException.class, () -> service.getSchedule("gone", null, REGION));

        Schedule recreated = createRateSchedule(service, "gone");
        created.setCreationDate(recreated.getCreationDate().minusSeconds(60));
        service.recordFire(created, REGION, Instant.parse("2026-04-21T12:00:00Z"));
        assertNull(service.getSchedule("gone", null, REGION).getLastFiredAt());
    }

    // Catches: a fire recorded while a group delete cascades through its schedules writing one back,
    // so it lived on in a deleted group and kept firing. The delete holds the lock until it is done.
    @Test
    void aFireIsNotRecordedWhileItsGroupIsBeingDeleted() throws Exception {
        CountDownLatch deleting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InMemoryStorage<String, Schedule> schedules = new InMemoryStorage<>() {
            @Override
            public void delete(String key) {
                deleting.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.delete(key);
            }
        };
        SchedulerService schedulers = new SchedulerService(new InMemoryStorage<>(), schedules,
                new RegionResolver(REGION, "000000000000"));
        schedulers.createScheduleGroup("team", Map.of(), REGION);
        Schedule created = schedulers.createSchedule(newRequest("in-group", "team", "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)), REGION);

        Thread groupDelete = Thread.ofPlatform().start(() -> schedulers.deleteScheduleGroup("team", REGION));
        assertTrue(deleting.await(5, TimeUnit.SECONDS), "the cascade should reach the schedule");
        Thread fire = Thread.ofPlatform().start(
                () -> schedulers.recordFire(created, REGION, Instant.parse("2026-04-21T12:00:00Z")));
        // Without the lock the fire runs to completion here instead of parking on the service's monitor.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (fire.getState() != Thread.State.BLOCKED && fire.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(Thread.State.BLOCKED, fire.getState(), "recording a fire should wait for the delete");
        release.countDown();
        groupDelete.join();
        fire.join();

        assertTrue(schedules.scan(key -> true).isEmpty(), "the deleted group's schedule must stay deleted");
    }

    // Catches BL-385 across a real restart: the last fire written to disk is there when the stores are
    // read back, so the dispatcher neither re-fires a one-time schedule nor catches a recurring one up.
    @Test
    void aRecordedFireSurvivesAReloadFromDisk(@TempDir Path dir) {
        Path groups = dir.resolve("scheduler-groups.json");
        Path schedules = dir.resolve("scheduler-schedules.json");
        SchedulerService before = new SchedulerService(
                new PersistentStorage<>(groups, new TypeReference<Map<String, ScheduleGroup>>() { }),
                new PersistentStorage<>(schedules, new TypeReference<Map<String, Schedule>>() { }),
                new RegionResolver(REGION, "000000000000"));
        Schedule created = createRateSchedule(before, "durable");
        Instant firedAt = Instant.parse("2026-04-21T12:00:00Z");
        before.recordFire(created, REGION, firedAt);

        PersistentStorage<String, ScheduleGroup> groupStore =
                new PersistentStorage<>(groups, new TypeReference<Map<String, ScheduleGroup>>() { });
        PersistentStorage<String, Schedule> scheduleStore =
                new PersistentStorage<>(schedules, new TypeReference<Map<String, Schedule>>() { });
        groupStore.load();
        scheduleStore.load();
        SchedulerService after = new SchedulerService(groupStore, scheduleStore,
                new RegionResolver(REGION, "000000000000"));

        assertEquals(firedAt, after.getSchedule("durable", null, REGION).getLastFiredAt());
    }

    /**
     * Tagging and untagging put a new map in place of the group's, never changing the one a tag lookup may be
     * copying, so a lookup during either reads one whole set.
     */
    @Test
    void taggingReplacesTheGroupsTagsAndLeavesTheOldSetWhole() {
        ScheduleGroup group = service.createScheduleGroup("tags", Map.of("team", "data"), REGION);
        Map<String, String> before = group.getTags();

        service.tagScheduleGroup("tags", REGION, Map.of("owner", "alice"));
        Map<String, String> tagged = service.getScheduleGroup("tags", REGION).getTags();
        service.untagScheduleGroup("tags", REGION, List.of("team"));

        assertEquals(Map.of("team", "data"), before);
        assertEquals(Map.of("team", "data", "owner", "alice"), tagged);
        assertEquals(Map.of("owner", "alice"), service.getScheduleGroup("tags", REGION).getTags());
    }

    /**
     * The tags IAM gives a resource-tag condition: the schedule group's, read on its whole ARN in the account and
     * Region it names, a pre-multi-account entry of the default account in place; none for anything else, the default
     * group before a request stores it among them.
     */
    @Test
    void storedTagsReadsTheScheduleGroupItsArnNames() {
        InMemoryStorage<String, ScheduleGroup> raw = new InMemoryStorage<>();
        SchedulerService accounts = new SchedulerService(new AccountAwareStorageBackend<>(raw, null, "000000000000"),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"));
        ScheduleGroup group = accounts.createScheduleGroup("tagged", Map.of("team", "data"), REGION);

        assertEquals(Map.of("team", "data"), accounts.storedTags(group.getArn()));
        assertEquals(Map.of(), accounts.storedTags(group.getArn().replace(":000000000000:", ":111122223333:")));
        assertEquals(Map.of(), accounts.storedTags(group.getArn().replace(REGION, "eu-west-1")));
        String schedule = group.getArn().replace("schedule-group/tagged", "schedule/tagged/s");
        assertEquals(Map.of(), accounts.storedTags(schedule));
        assertEquals(Map.of(), accounts.storedTags(accounts.findDefault("schedule-group", REGION).orElseThrow()));

        String legacyArn = group.getArn().replace("tagged", "legacy");
        ScheduleGroup legacy = new ScheduleGroup("legacy", legacyArn, "ACTIVE", Instant.now(), Instant.now());
        legacy.getTags().put("team", "old");
        raw.put("group:" + REGION + ":legacy", legacy);
        assertEquals(Map.of("team", "old"), accounts.storedTags(legacyArn));
        assertTrue(raw.get("group:" + REGION + ":legacy").isPresent());
    }
    @Test
    void getOrCreateDefaultGroup() {
        ScheduleGroup group = service.getOrCreateDefaultGroup(REGION);
        assertEquals("default", group.getName());
        assertEquals("ACTIVE", group.getState());
        assertTrue(group.getArn().contains("schedule-group/default"));
        assertTrue(group.getArn().contains(":scheduler:"));
    }

    @Test
    void getOrCreateDefaultGroupIsIdempotent() {
        ScheduleGroup first = service.getOrCreateDefaultGroup(REGION);
        ScheduleGroup second = service.getOrCreateDefaultGroup(REGION);
        assertEquals(first.getArn(), second.getArn());
        assertEquals(first.getCreationDate(), second.getCreationDate());
    }

    @Test
    void createScheduleGroup() {
        ScheduleGroup group = service.createScheduleGroup("my-group", null, REGION);
        assertEquals("my-group", group.getName());
        assertEquals("ACTIVE", group.getState());
        assertTrue(group.getArn().contains("schedule-group/my-group"));
    }

    @Test
    void createScheduleGroupWithTags() {
        ScheduleGroup group = service.createScheduleGroup(
                "tagged", Map.of("env", "test"), REGION);
        assertEquals("test", group.getTags().get("env"));
    }

    @Test
    void createScheduleGroupDuplicateThrows() {
        service.createScheduleGroup("dup", null, REGION);
        AwsException e = assertThrows(AwsException.class, () ->
                service.createScheduleGroup("dup", null, REGION));
        assertEquals("ConflictException", e.getErrorCode());
        assertEquals(409, e.getHttpStatus());
        assertEquals("Schedule group dup already exists.", e.getMessage());
    }

    @Test
    void createScheduleGroupReservedDefaultNameThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createScheduleGroup("default", null, REGION));
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("This operation cannot be performed on schedule group default.", e.getMessage());
    }

    @Test
    void createScheduleGroupBlankNameThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createScheduleGroup("", null, REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleGroupInvalidCharactersThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createScheduleGroup("bad name!", null, REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void getScheduleGroup() {
        service.createScheduleGroup("find-me", null, REGION);
        ScheduleGroup group = service.getScheduleGroup("find-me", REGION);
        assertEquals("find-me", group.getName());
    }

    @Test
    void getScheduleGroupNotFoundThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.getScheduleGroup("missing", REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void getScheduleGroupBlankReturnsDefault() {
        ScheduleGroup group = service.getScheduleGroup("", REGION);
        assertEquals("default", group.getName());
    }

    @Test
    void deleteScheduleGroup() {
        service.createScheduleGroup("to-delete", null, REGION);
        service.deleteScheduleGroup("to-delete", REGION);
        assertThrows(AwsException.class, () ->
                service.getScheduleGroup("to-delete", REGION));
    }

    @Test
    void deleteScheduleGroupCascadesSchedules() {
        service.createScheduleGroup("cascade-grp", null, REGION);
        service.createSchedule(
                newRequest("s1", "cascade-grp", "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.createSchedule(
                newRequest("s2", "cascade-grp", "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.deleteScheduleGroup("cascade-grp", REGION);
        assertThrows(AwsException.class, () ->
                service.getSchedule("s1", "cascade-grp", REGION));
        assertThrows(AwsException.class, () ->
                service.getSchedule("s2", "cascade-grp", REGION));
    }

    @Test
    void deleteDefaultGroupThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.deleteScheduleGroup("default", REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void deleteScheduleGroupNotFoundThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.deleteScheduleGroup("missing", REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals("Schedule group missing does not exist.", e.getMessage());
    }

    @Test
    void listScheduleGroupsIncludesDefault() {
        List<ScheduleGroup> groups = service.listScheduleGroups(null, REGION);
        assertTrue(groups.stream().anyMatch(g -> "default".equals(g.getName())));
    }

    @Test
    void listScheduleGroupsWithPrefix() {
        service.createScheduleGroup("alpha-1", null, REGION);
        service.createScheduleGroup("alpha-2", null, REGION);
        service.createScheduleGroup("beta-1", null, REGION);
        List<ScheduleGroup> result = service.listScheduleGroups("alpha", REGION);
        assertEquals(2, result.size());
        assertTrue(result.stream().allMatch(g -> g.getName().startsWith("alpha")));
    }

    @Test
    void scheduleGroupsAreRegionScoped() {
        service.createScheduleGroup("shared", null, "us-east-1");
        assertThrows(AwsException.class, () ->
                service.getScheduleGroup("shared", "us-west-2"));
    }

    // ──────────────────────────── Schedule tests ────────────────────────────

    @Test
    void createSchedule() {
        ScheduleRequest req = newRequest("my-schedule", null, "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null),
                new Target("arn:aws:lambda:us-east-1:000000000000:function:my-func",
                        "arn:aws:iam::000000000000:role/my-role", null, null));
        Schedule s = service.createSchedule(req, REGION);
        assertEquals("my-schedule", s.getName());
        assertEquals("default", s.getGroupName());
        assertEquals("ENABLED", s.getState());
        assertTrue(s.getArn().contains("schedule/default/my-schedule"));
        assertNotNull(s.getCreationDate());
        assertNotNull(s.getLastModificationDate());
    }

    @Test
    void createAndUpdateRejectInvalidExpressions() {
        Target target = new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null);
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        for (String expression : List.of("cron(invalid)", "cron(0 10 * * *)",
                "rate(0 minutes)", "rate(1 week)", "rate(1 hours)", "rate(5 hour)",
                "rate(1 minutes)", "rate(5 minute)", "rate(1 days)", "rate(5 day)",
                "at(2026-02-30T10:00:00)")) {
            ScheduleRequest invalid = newRequest("invalid", null, expression, window, target);
            AwsException createError = assertThrows(AwsException.class,
                    () -> service.createSchedule(invalid, REGION), expression);
            assertEquals("ValidationException", createError.getErrorCode());
            assertEquals(400, createError.getHttpStatus());
            assertEquals("Invalid Schedule Expression " + expression + ".", createError.getMessage());
        }

        ScheduleRequest valid = newRequest("existing", null, "rate(1 hour)", window, target);
        service.createSchedule(valid, REGION);
        for (String expression : List.of("cron(invalid)", "rate(1 week)", "rate(1 hours)", "rate(5 hour)")) {
            ScheduleRequest invalidUpdate = newRequest("existing", null, expression, window, target);
            AwsException updateError = assertThrows(AwsException.class,
                    () -> service.updateSchedule(invalidUpdate, REGION), expression);
            assertEquals("ValidationException", updateError.getErrorCode());
            assertEquals("Invalid Schedule Expression " + expression + ".", updateError.getMessage());
            assertEquals("rate(1 hour)", service.getSchedule("existing", null, REGION).getScheduleExpression());
        }
    }

    @Test
    void anUnknownTimezoneIsNamedBeforeABadExpression() {
        ScheduleRequest request = newRequest("zoned", null, "nope", new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null));
        request.setScheduleExpressionTimezone("Mars/Phobos");

        AwsException refused = assertThrows(AwsException.class, () -> service.createSchedule(request, REGION));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("Invalid timezone Mars/Phobos.", refused.getMessage());

        request.setScheduleExpressionTimezone(" ");
        assertEquals("Invalid timezone  .", refusal(request));
    }

    @Test
    void aBlankExpressionIsNotAMissingOne() {
        assertEquals("Invalid Schedule Expression  .", assertThrows(AwsException.class,
                () -> service.createSchedule(newRequest("blank", null, " ", new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)), REGION)).getMessage());
    }

    @Test
    void aNullPipelineParameterFailsAfterTheGroupLookupAndBeforeTheExpression() {
        Target target = new Target("arn:aws:sagemaker:us-east-1:000000000000:pipeline/p",
                "arn:aws:iam::000000000000:role/r", null, null);
        target.setSageMakerPipelineParameters(new SageMakerPipelineParameters(Collections.singletonList(null)));
        ScheduleRequest request = newRequest("pipeline", "missing", "nope", new FlexibleTimeWindow("OFF", null),
                target);
        assertEquals("Schedule group missing does not exist.", refusal(request));

        request.setGroupName(null);
        AwsException failed = assertThrows(AwsException.class, () -> service.createSchedule(request, REGION));
        assertEquals("InternalServerException", failed.getErrorCode());
        assertEquals(500, failed.getHttpStatus());
    }

    @Test
    void aKinesisPartitionKeyIsRequiredAndHoldsOneTo256Characters() {
        String path = "' at 'target.kinesisParameters.partitionKey' failed to satisfy constraint: Member must ";
        String tooLong = "k".repeat(257);
        assertPartitionKeyIsRefused(null, "Value null at 'target.kinesisParameters.partitionKey' failed to satisfy "
                + "constraint: Member must not be null");
        assertPartitionKeyIsRefused("", "Value '" + path + "have length greater than or equal to 1");
        assertPartitionKeyIsRefused(tooLong, "Value '" + tooLong + path + "have length less than or equal to 256");

        service.createSchedule(kinesisRequest("k".repeat(256)), REGION);
        assertEquals("k".repeat(256), service.getSchedule("stream", null, REGION).getTarget()
                .getKinesisParameters().getPartitionKey());
    }

    private void assertPartitionKeyIsRefused(String partitionKey, String violation) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createSchedule(kinesisRequest(partitionKey), REGION));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: " + violation, refused.getMessage());
    }

    @Test
    void theTargetArnIsCheckedAfterTheTimezoneAndBeforeTheGroup() {
        Target target = new Target("arn:aws:sqs:us-east-1:000000000000:q/x", "arn:aws:iam::000000000000:role/r", null,
                null);
        ScheduleRequest request = newRequest("target-arn", "no-such-group", "invalid",
                new FlexibleTimeWindow("FLEXIBLE", null), target);
        String refusal = "Parameter arn:aws:sqs:us-east-1:000000000000:q/x is not valid. "
                + "Reason: Provided Arn is not in correct format.";

        assertEquals(refusal, assertThrows(AwsException.class,
                () -> service.createSchedule(request, REGION)).getMessage());
        assertEquals(refusal, assertThrows(AwsException.class,
                () -> service.updateSchedule(request, REGION)).getMessage());

        request.setScheduleExpressionTimezone("x");
        assertEquals("Invalid timezone x.", assertThrows(AwsException.class,
                () -> service.createSchedule(request, REGION)).getMessage());
    }

    @Test
    void aMessageGroupIdHoldsOneTo128Characters() {
        Target target = new Target("arn:aws:sqs:us-east-1:000000000000:orders.fifo",
                "arn:aws:iam::000000000000:role/r", null, null);
        ScheduleRequest request = newRequest("group-id", null, "rate(1 hour)", new FlexibleTimeWindow("OFF", null),
                target);
        String path = "' at 'target.sqsParameters.messageGroupId' failed to satisfy constraint: Member must ";
        String tooLong = "g".repeat(129);

        target.setSqsParameters(new SqsParameters(""));
        assertEquals("1 validation error detected: Value '" + path + "have length greater than or equal to 1",
                refusal(request));
        target.setSqsParameters(new SqsParameters(tooLong));
        assertEquals("1 validation error detected: Value '" + tooLong + path
                + "have length less than or equal to 128", refusal(request));

        target.setSqsParameters(new SqsParameters("g".repeat(128)));
        service.createSchedule(request, REGION);
        assertEquals("g".repeat(128), service.getSchedule("group-id", null, REGION).getTarget().getSqsParameters()
                .getMessageGroupId());
    }

    @Test
    void targetParametersAreCheckedAfterTheInputsJsonAndBeforeItsConversionAndTheWindow() {
        Target target = new Target("arn:aws:ecs:us-east-1:000000000000:cluster/c", "arn:aws:iam::000000000000:role/r",
                "x", null);
        ScheduleRequest request = newRequest("parameters", "no-such-group", "invalid",
                new FlexibleTimeWindow("FLEXIBLE", null), target);
        EcsParameters parameters = new EcsParameters();
        parameters.setTaskDefinitionArn("family:1");
        target.setEcsParameters(parameters);

        assertTrue(refusal(request).startsWith("JSON syntax error in input for the target: "));
        target.setInput("[]");
        assertEquals("Parameters TaskDefinitionArn not valid for the target.", refusal(request));
        parameters.setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/family:1");
        assertTrue(refusal(request).startsWith("Unable to convert target input to TaskOverride, "));
        target.setInput(null);
        assertEquals("MaximumWindowInMinutes must be provided when FlexibleTimeWindowMode is set to FLEXIBLE.",
                refusal(request));
    }

    private String refusal(ScheduleRequest request) {
        String created = assertThrows(AwsException.class, () -> service.createSchedule(request, REGION)).getMessage();
        assertEquals(created,
                assertThrows(AwsException.class, () -> service.updateSchedule(request, REGION)).getMessage());
        return created;
    }

    private static ScheduleRequest kinesisRequest(String partitionKey) {
        Target target = new Target("arn:aws:kinesis:us-east-1:000000000000:stream/orders",
                "arn:aws:iam::000000000000:role/r", null, null);
        target.setKinesisParameters(new KinesisParameters(partitionKey));
        return newRequest("stream", null, "rate(1 hour)", new FlexibleTimeWindow("OFF", null), target);
    }

    @Test
    void createAndUpdateRejectInvalidTargetRoleArn() {
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        for (String roleArn : List.of("not-a-role-arn", "arn:aws:iam::123:role/r",
                "arn:aws:iam::000000000000:user/r")) {
            ScheduleRequest invalid = newRequest("invalid", null, "rate(1 hour)", window,
                    new Target(TARGET_ARN, roleArn, null, null));
            AwsException error = assertThrows(AwsException.class,
                    () -> service.createSchedule(invalid, REGION), roleArn);
            assertEquals("ValidationException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertTrue(error.getMessage().startsWith("1 validation error detected: Value '" + roleArn
                    + "' at 'target.roleArn' failed to satisfy constraint: Member must satisfy regular expression pattern: "));
            assertEquals("1 validation error detected: Value '" + roleArn
                    + "' at 'target.roleArn' failed to satisfy constraint: Member must satisfy regular expression pattern: "
                    + "arn:aws[a-z-]*:iam::\\d{12}:role\\/[\\w+=,.@\\/-]+", error.getMessage());
        }

        Target validTarget = new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/path/r", null, null);
        service.createSchedule(newRequest("existing", null, "rate(1 hour)", window, validTarget), REGION);
        ScheduleRequest invalidUpdate = newRequest("existing", null, "rate(1 hour)", window,
                new Target(TARGET_ARN, "not-a-role-arn", null, null));
        AwsException updateError = assertThrows(AwsException.class,
                () -> service.updateSchedule(invalidUpdate, REGION));
        assertEquals("ValidationException", updateError.getErrorCode());
        assertEquals(validTarget.getRoleArn(), service.getSchedule("existing", null, REGION).getTarget().getRoleArn());
    }

    @Test
    void aRoleOfAnotherAccountIsRefusedBeforeTheChecksBeyondTheModel() {
        String role = "arn:aws:iam::111122223333:role/r";
        String universal = "arn:aws:scheduler:::aws-sdk:sqs:sendMessage";
        String message = "{\"QueueUrl\":\"q\",\"MessageBody\":\"m\"}";
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        ScheduleRequest badTimezone = newRequest("cross", null, "rate(1 hour)", window,
                new Target(universal, role, message, null));
        badTimezone.setScheduleExpressionTimezone("Mars/Phobos");
        List<ScheduleRequest> requests = List.of(
                newRequest("cross", null, "rate(1 hour)", window, new Target(universal, role, message, null)),
                newRequest("cross", null, "rate(0 days)", window, new Target(universal, role, message, null)),
                badTimezone,
                newRequest("cross", null, "rate(1 hour)", new FlexibleTimeWindow("FLEXIBLE", null),
                        new Target(universal, role, message, null)),
                newRequest("cross", null, "rate(1 hour)", new FlexibleTimeWindow("OFF", 5),
                        new Target(universal, role, message, null)),
                newRequest("cross", "no-such-group", "rate(1 hour)", window, new Target(universal, role, message, null)),
                newRequest("cross", null, "rate(1 hour)", window, new Target(universal, role, null, null)),
                newRequest("cross", null, "rate(1 hour)", window, new Target(universal, role, "{", null)),
                newRequest("cross", null, "rate(1 hour)", window,
                        new Target("arn:aws:scheduler:::aws-sdk:sqs:noSuch", role, "{}", null)),
                newRequest("cross", null, "rate(1 hour)", window, new Target("notanarn", role, null, null)),
                newRequest("cross", null, "rate(1 hour)", window,
                        new Target("arn:aws:sqs:us-east-1:000000000000:q", role, null, null)));
        for (ScheduleRequest request : requests) {
            for (Executable call : List.<Executable>of(() -> service.createSchedule(request, REGION),
                    () -> service.updateSchedule(request, REGION))) {
                AwsException error = assertThrows(AwsException.class, call);
                assertEquals("AccessDeniedException", error.getErrorCode());
                assertEquals(403, error.getHttpStatus());
                assertEquals("Cross-account pass role is not allowed.", error.getMessage());
            }
        }
    }

    @Test
    void aRoleOfAnotherAccountIsRefusedAfterTheChecksOfTheModel() {
        String role = "arn:aws:iam::111122223333:role/r";
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        List<ScheduleRequest> requests = List.of(
                newRequest("bad name!", null, "rate(1 hour)", window, new Target(TARGET_ARN, role, null, null)),
                newRequest("cross", "bad group!", "rate(1 hour)", window, new Target(TARGET_ARN, role, null, null)),
                newRequest("cross", null, null, window, new Target(TARGET_ARN, role, null, null)),
                newRequest("cross", null, "rate(1 hour)", null, new Target(TARGET_ARN, role, null, null)),
                newRequest("cross", null, "rate(1 hour)", new FlexibleTimeWindow("BAD", null),
                        new Target(TARGET_ARN, role, null, null)),
                newRequest("cross", null, "rate(1 hour)", window, new Target(null, role, null, null)),
                newRequest("cross", null, "rate(1 hour)", window, new Target(TARGET_ARN, role, "", null)),
                newRequest("cross", null, "rate(1 hour)", window,
                        new Target(TARGET_ARN, "arn:aws:iam::111122223333:user/u", null, null)));
        for (ScheduleRequest request : requests) {
            for (Executable call : List.<Executable>of(() -> service.createSchedule(request, REGION),
                    () -> service.updateSchedule(request, REGION))) {
                AwsException error = assertThrows(AwsException.class, call);
                assertEquals("ValidationException", error.getErrorCode());
            }
        }
    }

    @Test
    void anUpdateToARoleOfAnotherAccountLeavesTheSchedule() {
        Schedule created = createRateSchedule(service, "existing");
        ScheduleRequest update = newRequest("existing", null, "rate(1 hour)", new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::111122223333:role/r", null, null));

        assertThrows(AwsException.class, () -> service.updateSchedule(update, REGION));

        assertEquals(created.getTarget().getRoleArn(),
                service.getSchedule("existing", null, REGION).getTarget().getRoleArn());
    }

    @Test
    void aRoleOfAnotherPartitionIsRefusedBeforeAnExistingScheduleIsNamed() {
        assertRoleIsRefusedBeforeAnExistingScheduleIsNamed(service, "arn:aws-us-gov:iam::000000000000:role/path/r",
                "The execution role you provide must belong to \"aws\" partition.");
    }

    @Test
    void aRoleIsHeldToThePartitionOfTheSchedulesRegion() {
        String chinaTarget = "arn:aws-cn:sqs:cn-north-1:000000000000:q";
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);

        service.createSchedule(newRequest("china", null, "rate(1 hour)", window,
                new Target(chinaTarget, "arn:aws-cn:iam::000000000000:role/r", null, null)), "cn-north-1");
        AwsException error = assertThrows(AwsException.class, () -> service.createSchedule(
                newRequest("commercial", null, "rate(1 hour)", window,
                        new Target(chinaTarget, "arn:aws:iam::000000000000:role/r", null, null)), "cn-north-1"));

        assertEquals("The execution role you provide must belong to \"aws-cn\" partition.", error.getMessage());
    }

    @Test
    void aRoleSchedulerCannotAssumeIsRefusedBeforeAnExistingScheduleIsNamed() {
        String refused = "arn:aws:iam::000000000000:role/refused";
        SchedulerService schedulers = new SchedulerService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), Clock.systemUTC(),
                schedule -> refused.equals(schedule.getTarget().getRoleArn())
                        ? Optional.of("The role " + refused + " does not exist.") : Optional.empty());

        assertRoleIsRefusedBeforeAnExistingScheduleIsNamed(schedulers, refused,
                "The execution role you provide must allow AWS EventBridge Scheduler to assume the role.");
    }

    /** Asserts where the check of {@code roleArn} sits among the other checks of a create and an update. */
    private void assertRoleIsRefusedBeforeAnExistingScheduleIsNamed(SchedulerService schedulers, String roleArn,
                                                                    String message) {
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        Target target = new Target(TARGET_ARN, roleArn, null, null);
        createRateSchedule(schedulers, "existing");

        for (Executable call : List.<Executable>of(
                () -> schedulers.createSchedule(newRequest("fresh", null, "rate(1 hour)", window, target), REGION),
                () -> schedulers.createSchedule(newRequest("existing", null, "rate(1 hour)", window, target), REGION),
                () -> schedulers.updateSchedule(newRequest("existing", null, "rate(1 hour)", window, target),
                        REGION))) {
            AwsException error = assertThrows(AwsException.class, call);
            assertEquals("ValidationException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertEquals(message, error.getMessage());
        }
        assertThrows(AwsException.class, () -> schedulers.getSchedule("fresh", null, REGION));
        assertEquals("arn:aws:iam::000000000000:role/r",
                schedulers.getSchedule("existing", null, REGION).getTarget().getRoleArn());

        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> schedulers.updateSchedule(
                newRequest("fresh", null, "rate(1 hour)", window, target), REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> schedulers.createSchedule(
                newRequest("fresh", "no-such-group", "rate(1 hour)", window, target), REGION)).getErrorCode());
        for (Executable call : List.<Executable>of(
                () -> schedulers.createSchedule(newRequest("fresh", null, "rate(0 days)", window, target), REGION),
                () -> schedulers.updateSchedule(newRequest("existing", null, "rate(0 days)", window, target),
                        REGION))) {
            assertEquals("Invalid Schedule Expression rate(0 days).", assertThrows(AwsException.class, call).getMessage());
        }
    }

    @Test
    void anUpdateThatKeepsTheRoleDoesNotCheckItAgain() {
        String kept = "arn:aws:iam::000000000000:role/r";
        String other = "arn:aws:iam::000000000000:role/other";
        Set<String> refused = new HashSet<>();
        SchedulerService schedulers = new SchedulerService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), Clock.systemUTC(),
                schedule -> refused.contains(schedule.getTarget().getRoleArn())
                        ? Optional.of("The role lost its trust.") : Optional.empty());
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        createRateSchedule(schedulers, "existing");
        refused.addAll(List.of(kept, other));

        Schedule updated = schedulers.updateSchedule(
                newRequest("existing", null, "rate(2 hours)", window, new Target(TARGET_ARN, kept, null, null)), REGION);

        assertEquals("rate(2 hours)", updated.getScheduleExpression());
        assertThrows(AwsException.class, () -> schedulers.updateSchedule(
                newRequest("existing", null, "rate(1 hour)", window, new Target(TARGET_ARN, other, null, null)), REGION));
        assertThrows(AwsException.class, () -> createRateSchedule(schedulers, "fresh"));
    }

    @Test
    void createAcceptsValidAtRateAndSixFieldCron() {
        Target target = new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null);
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        List<String> expressions = List.of("at(2026-10-01T10:00:00)", "rate(2 days)",
                "cron(0 10 ? * MON *)");
        for (int i = 0; i < expressions.size(); i++) {
            Schedule schedule = service.createSchedule(
                    newRequest("valid-" + i, null, expressions.get(i), window, target), REGION);
            assertEquals(expressions.get(i), schedule.getScheduleExpression());
        }
    }

    @Test
    void createScheduleInCustomGroup() {
        service.createScheduleGroup("custom", null, REGION);
        ScheduleRequest req = newRequest("my-schedule", "custom", "rate(5 minutes)",
                new FlexibleTimeWindow("OFF", null),
                new Target("arn:aws:sqs:us-east-1:000000000000:my-queue",
                        "arn:aws:iam::000000000000:role/r", null, null));
        Schedule s = service.createSchedule(req, REGION);
        assertEquals("custom", s.getGroupName());
        assertTrue(s.getArn().contains("schedule/custom/my-schedule"));
    }

    @Test
    void createScheduleMissingExpressionThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, null,
                                new FlexibleTimeWindow("OFF", null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleMissingFlexibleTimeWindowThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)", null,
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleMissingTargetThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null), null),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleMissingTargetArnThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target(null, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleMissingTargetRoleArnThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target(TARGET_ARN, null, null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleMissingFlexibleTimeWindowModeThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow(null, null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleInvalidFlexibleTimeWindowModeThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("INVALID", null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleFlexibleMissingMaxWindowThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("FLEXIBLE", null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleOffModeWithMaxWindowThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", 10),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleDeadLetterConfigMissingArnThrows() {
        Target target = new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null);
        target.setDeadLetterConfig(new DeadLetterConfig(null));
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", "no-such-group", "rate(1 hour)",
                                new FlexibleTimeWindow("FLEXIBLE", null), target),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("'null' is not a valid dead-letter resource.", e.getMessage());
    }

    @Test
    void createScheduleRejectsNonJsonInputForLambdaTarget() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target("arn:aws:lambda:us-east-1:000000000000:function:my-func",
                                        "arn:aws:iam::000000000000:role/my-role", "not json", null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void createScheduleRejectsNonJsonInputForEventBridgeTarget() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target("arn:aws:events:us-east-1:000000000000:event-bus/my-bus",
                                        "arn:aws:iam::000000000000:role/my-role", "{\"unterminated\":", null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void updateScheduleRejectsNonJsonInputForStepFunctionsTarget() {
        String stateMachineArn = "arn:aws:states:us-east-1:000000000000:stateMachine:my-workflow";
        service.createSchedule(
                newRequest("sfn-upd", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(stateMachineArn, "arn:aws:iam::000000000000:role/my-role", "{}", null)),
                REGION);
        AwsException e = assertThrows(AwsException.class, () ->
                service.updateSchedule(
                        newRequest("sfn-upd", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target(stateMachineArn, "arn:aws:iam::000000000000:role/my-role", "not json", null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleAcceptsTextInputForSqsTarget() {
        Schedule s = service.createSchedule(
                newRequest("sqs-text", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target("arn:aws:sqs:us-east-1:000000000000:my-queue",
                                "arn:aws:iam::000000000000:role/my-role", "plain text", null)),
                REGION);
        assertEquals("plain text", s.getTarget().getInput());
    }

    @Test
    void universalInputIsCheckedBeforeTheExpressionTheGroupAndTheSchedule() {
        Target target = new Target("arn:aws:scheduler:::aws-sdk:sqs:sendMessage",
                "arn:aws:iam::000000000000:role/my-role", "not json", null);
        ScheduleRequest request = newRequest("universal", "no-such-group", "nope",
                new FlexibleTimeWindow("FLEXIBLE", null), target);
        String message = "Invalid RequestJson provided. Reason The request json provided is invalid.";

        assertEquals(message, assertThrows(AwsException.class,
                () -> service.createSchedule(request, REGION)).getMessage());
        assertEquals(message, assertThrows(AwsException.class,
                () -> service.updateSchedule(request, REGION)).getMessage());
    }

    @Test
    void anEmptyInputIsTooShortForEveryTarget() {
        for (String arn : List.of("arn:aws:scheduler:::aws-sdk:sqs:sendMessage",
                "arn:aws:sqs:us-east-1:000000000000:q", "arn:aws:lambda:us-east-1:000000000000:function:f")) {
            ScheduleRequest request = newRequest("empty", null, "rate(1 hour)", new FlexibleTimeWindow("OFF", null),
                    new Target(arn, "arn:aws:iam::000000000000:role/my-role", "", null));
            assertEquals("1 validation error detected: Value '' at 'target.input' failed to satisfy constraint: "
                    + "Member must have length greater than or equal to 1", assertThrows(AwsException.class,
                    () -> service.createSchedule(request, REGION)).getMessage());
        }
    }

    @Test
    void updateScheduleMissingRequiredFieldsThrows() {
        service.createSchedule(
                newRequest("val-upd", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        AwsException e = assertThrows(AwsException.class, () ->
                service.updateSchedule(
                        newRequest("val-upd", null, null,
                                new FlexibleTimeWindow("OFF", null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void createScheduleDuplicateThrows() {
        service.createSchedule(
                newRequest("dup", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("dup", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ConflictException", e.getErrorCode());
    }

    @Test
    void theChecksOfACreateAndAnUpdateRunInTheOrderAwsRunsThem() {
        for (boolean update : List.of(false, true)) {
            BiFunction<ScheduleRequest, String, Schedule> call =
                    update ? service::updateSchedule : service::createSchedule;
            ScheduleRequest request = newRequest("ordered", "late-group", "nope",
                    new FlexibleTimeWindow("FLEXIBLE", null), new Target("arn:aws:scheduler:::aws-sdk:sqs:sendMessage",
                            "arn:aws:iam::000000000000:role/r", "{", null));
            request.setScheduleExpressionTimezone("Mars/Phobos");
            String region = update ? "eu-central-1" : REGION;

            assertRefused("Invalid timezone Mars/Phobos.", () -> call.apply(request, region));
            request.setScheduleExpressionTimezone("UTC");
            assertRefused("Invalid RequestJson provided. Reason The request json provided is invalid.",
                    () -> call.apply(request, region));
            request.getTarget().setInput("{\"QueueUrl\":\"q\",\"MessageBody\":\"m\"}");
            assertRefused("MaximumWindowInMinutes must be provided when FlexibleTimeWindowMode is set to FLEXIBLE.",
                    () -> call.apply(request, region));
            request.setFlexibleTimeWindow(new FlexibleTimeWindow("OFF", 5));
            assertRefused("MaximumWindowInMinutes must not be provided when FlexibleTimeWindowMode is set to OFF.",
                    () -> call.apply(request, region));
            request.setFlexibleTimeWindow(new FlexibleTimeWindow("OFF", null));
            assertRefused("Schedule group late-group does not exist.", () -> call.apply(request, region));
            service.createScheduleGroup("late-group", null, region);
            if (update) {
                assertRefused("Schedule ordered does not exist.", () -> call.apply(request, region));
                request.setScheduleExpression("rate(1 hour)");
                service.createSchedule(request, region);
                request.setScheduleExpression("nope");
            }
            assertRefused("Invalid Schedule Expression nope.", () -> call.apply(request, region));
            request.setScheduleExpression("rate(1 hour)");
            assertEquals("ordered", call.apply(request, region).getName());
        }
    }

    private static void assertRefused(String message, Executable call) {
        assertEquals(message, assertThrows(AwsException.class, call).getMessage());
    }

    @Test
    void aScheduleOperationInAMissingGroupNamesTheGroup() {
        String message = "Schedule group nowhere does not exist.";
        assertRefused(message, () -> service.getSchedule("s", "nowhere", REGION));
        assertRefused(message, () -> service.deleteSchedule("s", "nowhere", REGION));
        assertRefused(message, () -> service.listSchedules("nowhere", null, null, null, null, REGION));
        AwsException badToken = assertThrows(AwsException.class,
                () -> service.listSchedules("nowhere", null, null, null, "nope", REGION));
        assertEquals("ValidationException", badToken.getErrorCode());
    }

    @Test
    void createScheduleInNonExistentGroupThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createSchedule(
                        newRequest("s", "no-such-group", "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void getSchedule() {
        service.createSchedule(
                newRequest("find-me", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        Schedule s = service.getSchedule("find-me", null, REGION);
        assertEquals("find-me", s.getName());
    }

    @Test
    void getScheduleNotFoundThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.getSchedule("missing", null, REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals("Schedule missing does not exist.", e.getMessage());
    }

    @Test
    void taggingAndUntaggingUpdateTheStoredGroupsModificationDate() {
        TestTime time = TestTime.create();
        SchedulerService schedules = serviceWithClock(time);
        Instant createdAt = time.now();
        schedules.createScheduleGroup("tagged", Map.of(), REGION);
        ScheduleGroup group = schedules.getScheduleGroup("tagged", REGION);
        assertEquals(createdAt, group.getCreationDate());
        assertEquals(createdAt, group.getLastModificationDate());

        time.advance(Duration.ofHours(1));
        schedules.tagScheduleGroup("tagged", REGION, Map.of("owner", "example"));
        group = schedules.getScheduleGroup("tagged", REGION);
        assertEquals(createdAt, group.getCreationDate());
        assertEquals(time.now(), group.getLastModificationDate());

        time.advance(Duration.ofHours(2));
        schedules.untagScheduleGroup("tagged", REGION, List.of("owner"));
        group = schedules.getScheduleGroup("tagged", REGION);
        assertEquals(createdAt, group.getCreationDate());
        assertEquals(time.now(), group.getLastModificationDate());
    }

    @Test
    void updateSchedule() {
        TestTime time = TestTime.create();
        service = serviceWithClock(time);
        Instant createdAt = time.now();
        ScheduleRequest createReq = newRequest("upd", null, "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null));
        createReq.setDescription("original desc");
        Schedule created = service.createSchedule(createReq, REGION);
        assertEquals(createdAt, created.getCreationDate());
        assertEquals(createdAt, created.getLastModificationDate());

        time.advance(Duration.ofHours(1));
        ScheduleRequest updateReq = newRequest("upd", null, "rate(5 minutes)",
                new FlexibleTimeWindow("FLEXIBLE", 10),
                new Target(OTHER_TARGET_ARN, "arn:aws:iam::000000000000:role/r2", "{}", null));
        updateReq.setScheduleExpressionTimezone("UTC");
        updateReq.setDescription("updated desc");
        updateReq.setState("DISABLED");
        Schedule updated = service.updateSchedule(updateReq, REGION);
        assertEquals("rate(5 minutes)", updated.getScheduleExpression());
        assertEquals("DISABLED", updated.getState());
        assertEquals("updated desc", updated.getDescription());
        Schedule stored = service.getSchedule("upd", null, REGION);
        assertEquals(createdAt, stored.getCreationDate());
        assertEquals(time.now(), stored.getLastModificationDate());
    }

    @Test
    void createAndUpdatePreserveRecurringExpressionAndTimezone() {
        Target target = new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null);
        FlexibleTimeWindow window = new FlexibleTimeWindow("OFF", null);
        Schedule created = service.createSchedule(
                newRequest("recurring", null, "rate(1 day)", window, target), REGION);
        assertEquals("rate(1 day)", created.getScheduleExpression());
        assertNull(created.getScheduleExpressionTimezone());

        ScheduleRequest update = newRequest("recurring", null, "cron(30 8 * * ? *)", window, target);
        update.setScheduleExpressionTimezone("America/Los_Angeles");
        Schedule updated = service.updateSchedule(update, REGION);
        Schedule fetched = service.getSchedule("recurring", null, REGION);
        assertEquals("cron(30 8 * * ? *)", updated.getScheduleExpression());
        assertEquals("America/Los_Angeles", fetched.getScheduleExpressionTimezone());
        assertEquals(Instant.parse("2026-04-21T15:30:00Z"),
                SchedulerExpressionParser.nextCronFire(fetched.getScheduleExpression(),
                        Instant.parse("2026-04-21T00:00:00Z"),
                        fetched.getScheduleExpressionTimezone()));
    }

    @Test
    void updateScheduleNotFoundThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.updateSchedule(
                        newRequest("missing", null, "rate(1 hour)",
                                new FlexibleTimeWindow("OFF", null),
                                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                        REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void deleteSchedule() {
        service.createSchedule(
                newRequest("to-del", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.deleteSchedule("to-del", null, REGION);
        assertThrows(AwsException.class, () ->
                service.getSchedule("to-del", null, REGION));
    }

    @Test
    void deleteScheduleNotFoundThrows() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.deleteSchedule("missing", null, REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void listSchedules() {
        service.createSchedule(
                newRequest("s1", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.createSchedule(
                newRequest("s2", null, "rate(2 hours)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        List<Schedule> result = service.listSchedules(null, null, null, REGION);
        assertEquals(2, result.size());
    }

    @Test
    void listSchedulesAcrossGroups() {
        service.createScheduleGroup("group-a", null, REGION);
        service.createSchedule(
                newRequest("s-default", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.createSchedule(
                newRequest("s-group-a", "group-a", "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        List<Schedule> result = service.listSchedules(null, null, null, REGION);
        assertEquals(2, result.size());
        assertTrue(result.stream().anyMatch(s -> "s-default".equals(s.getName())));
        assertTrue(result.stream().anyMatch(s -> "s-group-a".equals(s.getName())));
    }

    @Test
    void listSchedulesFilteredByGroup() {
        service.createScheduleGroup("group-b", null, REGION);
        service.createSchedule(
                newRequest("s-in-default", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.createSchedule(
                newRequest("s-in-group-b", "group-b", "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        List<Schedule> result = service.listSchedules("group-b", null, null, REGION);
        assertEquals(1, result.size());
        assertEquals("s-in-group-b", result.get(0).getName());
    }

    @Test
    void listSchedulesWithNamePrefix() {
        service.createSchedule(
                newRequest("alpha-1", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.createSchedule(
                newRequest("alpha-2", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        service.createSchedule(
                newRequest("beta-1", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                REGION);
        List<Schedule> result = service.listSchedules(null, "alpha", null, REGION);
        assertEquals(2, result.size());
        assertTrue(result.stream().allMatch(s -> s.getName().startsWith("alpha")));
    }

    @Test
    void listSchedulesWithStateFilter() {
        ScheduleRequest enabledReq = newRequest("enabled-1", null, "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null));
        enabledReq.setState("ENABLED");
        service.createSchedule(enabledReq, REGION);

        ScheduleRequest disabledReq = newRequest("disabled-1", null, "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null));
        disabledReq.setState("DISABLED");
        service.createSchedule(disabledReq, REGION);

        List<Schedule> result = service.listSchedules(null, null, "DISABLED", REGION);
        assertEquals(1, result.size());
        assertEquals("disabled-1", result.get(0).getName());
    }

    @Test
    void listScheduleGroupsPagesWithNextToken() {
        service.createScheduleGroup("page-a", null, REGION);
        service.createScheduleGroup("page-b", null, REGION);

        PaginatedResult<ScheduleGroup> first = service.listScheduleGroups("page-", 1, null, REGION);
        assertEquals(List.of("page-a"), first.items().stream().map(ScheduleGroup::getName).toList());
        assertNotNull(first.nextToken());

        PaginatedResult<ScheduleGroup> second = service.listScheduleGroups("page-", 1, first.nextToken(), REGION);
        assertEquals(List.of("page-b"), second.items().stream().map(ScheduleGroup::getName).toList());
        assertNull(second.nextToken());
    }

    @Test
    void listSchedulesPagesWithinGroupAndState() {
        service.createScheduleGroup("paged", null, REGION);
        for (String name : List.of("p-1", "p-2", "p-3")) {
            ScheduleRequest req = newRequest(name, "paged", "rate(1 hour)",
                    new FlexibleTimeWindow("OFF", null),
                    new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null));
            req.setState("p-2".equals(name) ? "DISABLED" : "ENABLED");
            service.createSchedule(req, REGION);
        }

        PaginatedResult<Schedule> first = service.listSchedules("paged", "p-", "ENABLED", 1, null, REGION);
        assertEquals(List.of("p-1"), first.items().stream().map(Schedule::getName).toList());
        assertNotNull(first.nextToken());

        PaginatedResult<Schedule> second = service.listSchedules("paged", "p-", "ENABLED", 1,
                first.nextToken(), REGION);
        assertEquals(List.of("p-3"), second.items().stream().map(Schedule::getName).toList());
        assertNull(second.nextToken());
    }

    @Test
    void listSchedulesPagesAcrossGroups() {
        service.createScheduleGroup("g-a", null, REGION);
        service.createScheduleGroup("g-b", null, REGION);
        for (String group : List.of("g-a", "g-b")) {
            service.createSchedule(newRequest("same", group, "rate(1 hour)",
                    new FlexibleTimeWindow("OFF", null),
                    new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)), REGION);
        }

        PaginatedResult<Schedule> first = service.listSchedules(null, null, null, 1, null, REGION);
        PaginatedResult<Schedule> second = service.listSchedules(null, null, null, 1, first.nextToken(), REGION);
        assertEquals("g-a", first.items().get(0).getGroupName());
        assertEquals("g-b", second.items().get(0).getGroupName());
        assertNull(second.nextToken());
    }

    @Test
    void listOperationsRejectOutOfRangeMaxResults() {
        for (Integer maxResults : List.of(0, 101)) {
            AwsException groups = assertThrows(AwsException.class, () ->
                    service.listScheduleGroups(null, maxResults, null, REGION));
            assertEquals("ValidationException", groups.getErrorCode());
            assertEquals(400, groups.getHttpStatus());
            AwsException schedules = assertThrows(AwsException.class, () ->
                    service.listSchedules(null, null, null, maxResults, null, REGION));
            assertEquals("ValidationException", schedules.getErrorCode());
        }
    }

    @Test
    void listOperationsRejectForeignOrBogusNextToken() {
        service.createScheduleGroup("tok-a", null, REGION);
        service.createScheduleGroup("tok-b", null, REGION);
        String groupToken = service.listScheduleGroups(null, 1, null, REGION).nextToken();

        AwsException bogus = assertThrows(AwsException.class, () ->
                service.listScheduleGroups(null, 1, "not-a-token", REGION));
        assertEquals("ValidationException", bogus.getErrorCode());
        assertEquals(400, bogus.getHttpStatus());
        AwsException foreign = assertThrows(AwsException.class, () ->
                service.listSchedules(null, null, null, 1, groupToken, REGION));
        assertEquals("ValidationException", foreign.getErrorCode());
        AwsException emptyGroups = assertThrows(AwsException.class, () ->
                service.listScheduleGroups(null, 1, "", REGION));
        assertEquals("ValidationException", emptyGroups.getErrorCode());
        assertEquals(400, emptyGroups.getHttpStatus());
        assertEquals("Pagination token must be between 1 and 2048 characters.", emptyGroups.getMessage());
        AwsException emptySchedules = assertThrows(AwsException.class, () ->
                service.listSchedules(null, null, null, 1, "", REGION));
        assertEquals("ValidationException", emptySchedules.getErrorCode());
        assertEquals(400, emptySchedules.getHttpStatus());
        assertEquals("Pagination token must be between 1 and 2048 characters.", emptySchedules.getMessage());
    }

    @Test
    void listOperationsRejectOverLengthNextToken() {
        String overLength = "x".repeat(2049);

        AwsException groups = assertThrows(AwsException.class, () ->
                service.listScheduleGroups(null, 1, overLength, REGION));
        assertEquals("ValidationException", groups.getErrorCode());
        assertEquals(400, groups.getHttpStatus());
        assertEquals("Pagination token must not exceed 2048 characters.", groups.getMessage());
        AwsException schedules = assertThrows(AwsException.class, () ->
                service.listSchedules(null, null, null, 1, overLength, REGION));
        assertEquals("ValidationException", schedules.getErrorCode());
        assertEquals(400, schedules.getHttpStatus());
        assertEquals("Pagination token must not exceed 2048 characters.", schedules.getMessage());
    }

    @Test
    void createScheduleWithDeadLetterConfig() {
        Target target = new Target("arn:aws:lambda:us-east-1:000000000000:function:my-func",
                "arn:aws:iam::000000000000:role/my-role", null, null);
        target.setDeadLetterConfig(new DeadLetterConfig("arn:aws:sqs:us-east-1:000000000000:dlq"));
        ScheduleRequest req = newRequest("dlc-schedule", null, "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null), target);
        Schedule s = service.createSchedule(req, REGION);
        assertNotNull(s.getTarget().getDeadLetterConfig());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:dlq",
                s.getTarget().getDeadLetterConfig().getArn());
    }

    @Test
    void updateScheduleOverwritesDeadLetterConfig() {
        Target target = new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null);
        target.setDeadLetterConfig(new DeadLetterConfig("arn:aws:sqs:us-east-1:000000000000:dlq"));
        service.createSchedule(
                newRequest("dlc-upd", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null), target),
                REGION);

        Target updatedTarget = new Target(OTHER_TARGET_ARN, "arn:aws:iam::000000000000:role/r2", null, null);
        updatedTarget.setDeadLetterConfig(new DeadLetterConfig("arn:aws:sqs:us-east-1:000000000000:dlq-updated"));
        ScheduleRequest updateReq = newRequest("dlc-upd", null, "rate(5 minutes)",
                new FlexibleTimeWindow("OFF", null), updatedTarget);
        Schedule updated = service.updateSchedule(updateReq, REGION);
        assertEquals("arn:aws:sqs:us-east-1:000000000000:dlq-updated",
                updated.getTarget().getDeadLetterConfig().getArn());
    }

    @Test
    void createScheduleWithRetryPolicy() {
        Target target = new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null);
        target.setRetryPolicy(new RetryPolicy(3600, 5));
        ScheduleRequest req = newRequest("retry-schedule", null, "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null), target);
        Schedule s = service.createSchedule(req, REGION);
        assertNotNull(s.getTarget().getRetryPolicy());
        assertEquals(3600, s.getTarget().getRetryPolicy().getMaximumEventAgeInSeconds());
        assertEquals(5, s.getTarget().getRetryPolicy().getMaximumRetryAttempts());
    }

    @Test
    void createScheduleWithStartAndEndDate() {
        Instant start = Instant.parse("2026-06-01T00:00:00Z");
        Instant end = Instant.parse("2026-12-31T23:59:59Z");
        ScheduleRequest req = newRequest("dated-schedule", null, "rate(1 hour)",
                new FlexibleTimeWindow("OFF", null),
                new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null));
        req.setStartDate(start);
        req.setEndDate(end);
        Schedule s = service.createSchedule(req, REGION);
        assertEquals(start, s.getStartDate());
        assertEquals(end, s.getEndDate());

        Schedule fetched = service.getSchedule("dated-schedule", null, REGION);
        assertEquals(start, fetched.getStartDate());
        assertEquals(end, fetched.getEndDate());
    }

    @Test
    void schedulesAreRegionScoped() {
        service.createSchedule(
                newRequest("regional", null, "rate(1 hour)",
                        new FlexibleTimeWindow("OFF", null),
                        new Target(TARGET_ARN, "arn:aws:iam::000000000000:role/r", null, null)),
                "us-east-1");
        assertThrows(AwsException.class, () ->
                service.getSchedule("regional", null, "us-west-2"));
    }
}
