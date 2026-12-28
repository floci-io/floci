package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.autoscaling.AutoScalingService.FailedScheduledAction;
import io.floci.aws.services.autoscaling.AutoScalingService.ScheduledActionRequest;
import io.floci.aws.services.autoscaling.model.ScheduledAction;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.GROUP;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** What the schedule operations store, and what they refuse one by one or all at once. */
class AutoScalingBatchScheduledActionsTest {

    private static final Instant NOON = Instant.parse("2030-01-01T12:00:00Z");

    private final AutoScalingService service =
            AutoScalingGroupFixtures.service(mock(ElbV2Service.class), mock(ElbClassicService.class));

    @BeforeEach
    void storeTheGroup() {
        AutoScalingGroupFixtures.ordinaryGroup(service);
    }

    @Test
    void aBatchStoresTheGoodActionsAndReturnsTheOthers() {
        put("noon", NOON, null, null, null);

        List<FailedScheduledAction> failed = service.batchPutScheduledUpdateGroupAction(REGION, GROUP, List.of(
                request("good", NOON.plusSeconds(60), "0 7 * * 1-5"),
                request("twice", null, "0 8 * * *"),
                request("twice", null, "0 9 * * *"),
                request("clash", NOON, null),
                request("cron", null, "often")));

        assertEquals(List.of(
                failure("twice", "Duplicate scheduled action name"),
                failure("twice", "Duplicate scheduled action name"),
                failure("clash", "A future action already exists with the same scheduled start time"),
                failure("cron", "Given recurrence string: often is invalid")), failed);
        assertEquals(List.of("good", "noon"), names());
    }

    @Test
    void aBatchDeleteReturnsTheNamesTheGroupDoesNotHave() {
        put("noon", NOON, null, null, null);
        put("later", NOON.plusSeconds(60), null, null, null);

        assertEquals(List.of(failure("ghost", "Scheduled action name not found")),
                service.batchDeleteScheduledAction(REGION, GROUP, List.of("ghost", "noon")));
        assertEquals(List.of("later"), names());
    }

    @Test
    void aBatchHasFiftyActionsAtMost() {
        assertEquals("ValidationError", assertThrows(AwsException.class, () -> service.batchDeleteScheduledAction(
                REGION, GROUP, Collections.nCopies(51, "noon"))).getErrorCode());
    }

    @Test
    void theOperationsRefuseAMissingGroupWithoutItsName() {
        String message = "AutoScalingGroup name not found - null";
        assertEquals(message, assertThrows(AwsException.class, () -> service.batchPutScheduledUpdateGroupAction(
                REGION, "absent", List.of(request("noon", NOON, null)))).getMessage());
        assertEquals(message, assertThrows(AwsException.class, () -> service.batchDeleteScheduledAction(
                REGION, "absent", List.of("noon"))).getMessage());
        assertEquals(message, assertThrows(AwsException.class, () -> service.deleteScheduledAction(
                REGION, "absent", "noon")).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "2030-01-01T11:00:00Z | - | - | Given end time must be after start time",
            "- | often | - | Given recurrence string: often is invalid",
            "- | - | Mars/Olympus | Time zone specified does not conform to standardized time zones found in IANA "
                    + "Time Zone Database"})
    void anActionThatCouldNotRunIsRefused(Instant end, String recurrence, String timeZone, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> put("noon", NOON, end, recurrence, timeZone));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        assertEquals(List.of(), names());
    }

    @Test
    void anActionKeepsItsStartTimeToItself() {
        put("noon", NOON, null, null, null);
        put("noon", NOON, null, null, "Europe/London");

        AwsException refused = assertThrows(AwsException.class, () -> put("other", NOON, null, null, null));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Scheduled action with this scheduled start time already exists", refused.getMessage());
        assertEquals(List.of("noon"), names());
    }

    @Test
    void aGroupHasAHundredAndTwentyFiveActionsAtMost() {
        IntStream.range(0, 125).forEach(index -> put("action-" + index, NOON.plusSeconds(index), null, null, null));
        put("action-0", NOON, null, "0 7 * * *", null);

        AwsException refused = assertThrows(AwsException.class,
                () -> put("one-more", NOON.minusSeconds(1), null, null, null));

        assertEquals("LimitExceeded", refused.getErrorCode());
        assertEquals("The maximum limit of 125 scheduled actions has been reached.", refused.getMessage());
    }

    private void put(String name, Instant start, Instant end, String recurrence, String timeZone) {
        service.putScheduledUpdateGroupAction(REGION, GROUP, name, start, end, recurrence, timeZone, 0, 1, 1);
    }

    private List<String> names() {
        return service.describeScheduledActions(REGION, GROUP, List.of()).stream()
                .map(ScheduledAction::getScheduledActionName).sorted().toList();
    }

    private static ScheduledActionRequest request(String name, Instant start, String recurrence) {
        return new ScheduledActionRequest(name, start, null, recurrence, null, 0, 1, 1);
    }

    private static FailedScheduledAction failure(String name, String message) {
        return new FailedScheduledAction(name, "ValidationError", message);
    }
}
