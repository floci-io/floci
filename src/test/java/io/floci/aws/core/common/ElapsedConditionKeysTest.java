package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code kms:TrailingDaysWithoutKeyUsage}, as the request condition key table gives it from the KMS developer guide's
 * formulas, counts the guide's own examples: a key last used 89.9 days ago, one created ten days after tracking
 * started, and one created before tracking started fifteen days ago.
 */
class ElapsedConditionKeysTest {

    private static final String KEY = "kms:TrailingDaysWithoutKeyUsage";
    private static final Instant NOW = Instant.parse("2026-04-30T00:00:00Z");

    @Test
    void theTableGivesDisableKeyAndScheduleKeyDeletionTheKeyAndReEncryptBothOfItsKeys() {
        for (String action : List.of("kms:DisableKey", "kms:ScheduleKeyDeletion")) {
            assertEquals(List.of(KEY), ElapsedConditionKeys.of(action).stream()
                    .map(ElapsedConditionKeys.Elapsed::key).toList());
        }
        assertTrue(ElapsedConditionKeys.of("kms:EnableKey").isEmpty());
        assertEquals(List.of("KeyId"), ElapsedConditionKeys.recordedResources("kms:Encrypt"));
        assertEquals(List.of("KeyId", "SourceKeyId"), ElapsedConditionKeys.recordedResources("kms:ReEncrypt"));
        // A use no record holds, as the guide's list of tracked operations leaves DescribeKey out.
        assertTrue(ElapsedConditionKeys.recordedResources("kms:DescribeKey").isEmpty());
    }

    @Test
    void aKeyUsedSinceTrackingStartedCountsTheWholeDaysSinceItsLastUseRoundedDown() {
        Instant used = NOW.minus(Duration.ofMinutes((long) (89.9 * 24 * 60)));
        assertEquals("89", value(Map.of("KeyCreationDate", "2025-01-01T00:00:00Z",
                "TrackingStartDate", "2025-06-01T00:00:00Z", "KeyLastUsage.Timestamp", used.toString())));
    }

    @Test
    void aKeyNeverUsedCountsFromItsCreationWhenCreatedOnOrAfterTrackingStarted() {
        assertEquals("10", value(Map.of("KeyCreationDate", "2026-04-20T00:00:00Z",
                "TrackingStartDate", "2026-04-20T00:00:00Z")));
    }

    @Test
    void aKeyNeverUsedCountsFromTheStartOfTrackingWhenCreatedBeforeIt() {
        assertEquals("15", value(Map.of("KeyCreationDate", "2025-01-01T00:00:00Z",
                "TrackingStartDate", "2026-04-15T00:00:00Z")));
    }

    @Test
    void aRecordWithoutTheDatesAFormulaNeedsGivesNoValue() {
        assertNull(value(Map.of()));
        assertNull(value(Map.of("TrackingStartDate", "2026-04-15T00:00:00Z")));
        assertNull(value(Map.of("KeyCreationDate", "not a date", "TrackingStartDate", "2026-04-15T00:00:00Z")));
    }

    private static String value(Map<String, String> record) {
        ElapsedConditionKeys.Elapsed elapsed = ElapsedConditionKeys.of("kms:DisableKey").getFirst();
        Map<String, List<String>> values = new HashMap<>();
        record.forEach((member, value) -> values.put(member, List.of(value)));
        return elapsed.value(values, NOW);
    }
}
