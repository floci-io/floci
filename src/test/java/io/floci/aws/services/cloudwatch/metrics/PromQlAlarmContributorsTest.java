package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.AlarmContributor;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmPromQlCriteria;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A PromQL alarm's contributors move as the guide's "PromQL alarms" page and Prometheus's alerting rules move them. */
class PromQlAlarmContributorsTest {

    private static final long T0 = 1_790_000_000_000L;

    @Test
    void aSeriesReturnedWithNoPendingPeriodIsInAlarmAtOnce() {
        PromQlAlarmContributors.Outcome outcome = PromQlAlarmContributors.evaluate(List.of(), returned("a"),
                criteria(null, null), T0);

        assertEquals(1, outcome.inAlarm());
        assertEquals("1 time series evaluated to ALARM", outcome.reason());
        assertEquals(1, outcome.transitions().size());
        assertEquals("OK", outcome.transitions().getFirst().oldState());
        assertEquals("ALARM", outcome.transitions().getFirst().newState());
        assertEquals(Map.of("host", "a"), outcome.contributors().getFirst().attributes());
        assertEquals(T0, outcome.contributors().getFirst().transitionedAt());
    }

    @Test
    void aSeriesGoesToAlarmOnceItHasBreachedForThePendingPeriod() {
        AlarmPromQlCriteria criteria = criteria(60, null);
        PromQlAlarmContributors.Outcome first = PromQlAlarmContributors.evaluate(List.of(), returned("a"), criteria, T0);
        PromQlAlarmContributors.Outcome early = PromQlAlarmContributors.evaluate(first.contributors(), returned("a"),
                criteria, T0 + 59_999);
        PromQlAlarmContributors.Outcome due = PromQlAlarmContributors.evaluate(early.contributors(), returned("a"),
                criteria, T0 + 60_000);

        assertEquals(AlarmContributor.PENDING, first.contributors().getFirst().state());
        assertEquals(PromQlAlarmContributors.NONE_IN_ALARM, first.reason());
        assertTrue(early.transitions().isEmpty());
        assertEquals(0, early.inAlarm());
        assertEquals(1, due.inAlarm());
        assertEquals(T0 + 60_000, due.contributors().getFirst().transitionedAt());
    }

    @Test
    void aPendingSeriesThatStopsBeingReturnedIsDroppedWithoutATransition() {
        AlarmPromQlCriteria criteria = criteria(60, 300);
        PromQlAlarmContributors.Outcome first = PromQlAlarmContributors.evaluate(List.of(), returned("a"), criteria, T0);
        PromQlAlarmContributors.Outcome gone = PromQlAlarmContributors.evaluate(first.contributors(), returned(),
                criteria, T0 + 10_000);
        PromQlAlarmContributors.Outcome back = PromQlAlarmContributors.evaluate(gone.contributors(), returned("a"),
                criteria, T0 + 20_000);

        assertTrue(gone.contributors().isEmpty());
        assertTrue(gone.transitions().isEmpty());
        assertEquals(T0 + 20_000, back.contributors().getFirst().activeAt(), "its pending period starts again");
    }

    @Test
    void aContributorInAlarmRecoversAtOnceWithNoRecoveryPeriod() {
        AlarmPromQlCriteria criteria = criteria(null, null);
        PromQlAlarmContributors.Outcome alarmed = PromQlAlarmContributors.evaluate(List.of(), returned("a", "b"),
                criteria, T0);
        PromQlAlarmContributors.Outcome recovered = PromQlAlarmContributors.evaluate(alarmed.contributors(),
                returned("b"), criteria, T0 + 10_000);

        assertEquals("2 time series evaluated to ALARM", alarmed.reason());
        assertEquals(1, recovered.inAlarm());
        assertEquals(1, recovered.transitions().size());
        PromQlAlarmContributors.Transition transition = recovered.transitions().getFirst();
        assertEquals(Map.of("host", "a"), transition.contributor().attributes());
        assertEquals("ALARM", transition.oldState());
        assertEquals("OK", transition.newState());
        assertEquals(T0 + 10_000, transition.contributor().transitionedAt());
    }

    @Test
    void anAbsentContributorStaysInAlarmForTheRecoveryPeriodUnlessItIsReturnedAgain() {
        AlarmPromQlCriteria criteria = criteria(null, 120);
        PromQlAlarmContributors.Outcome alarmed = PromQlAlarmContributors.evaluate(List.of(), returned("a"), criteria,
                T0);
        PromQlAlarmContributors.Outcome absent = PromQlAlarmContributors.evaluate(alarmed.contributors(), returned(),
                criteria, T0 + 10_000);
        PromQlAlarmContributors.Outcome back = PromQlAlarmContributors.evaluate(absent.contributors(), returned("a"),
                criteria, T0 + 20_000);
        PromQlAlarmContributors.Outcome absentAgain = PromQlAlarmContributors.evaluate(back.contributors(), returned(),
                criteria, T0 + 30_000);
        PromQlAlarmContributors.Outcome stillAlarm = PromQlAlarmContributors.evaluate(absentAgain.contributors(),
                returned(), criteria, T0 + 149_999);
        PromQlAlarmContributors.Outcome recovered = PromQlAlarmContributors.evaluate(stillAlarm.contributors(),
                returned(), criteria, T0 + 150_000);

        assertEquals(T0 + 10_000, absent.contributors().getFirst().absentSince());
        assertEquals(1, absent.inAlarm());
        assertNull(back.contributors().getFirst().absentSince(), "a contributor returned again stops recovering");
        assertEquals(T0 + 30_000, absentAgain.contributors().getFirst().absentSince());
        assertEquals(1, stillAlarm.inAlarm());
        assertTrue(stillAlarm.transitions().isEmpty());
        assertEquals(0, recovered.inAlarm());
        assertEquals(PromQlAlarmContributors.NONE_IN_ALARM, recovered.reason());
        assertEquals("OK", recovered.transitions().getFirst().newState());
    }

    @Test
    void atMostAHundredContributorsAreInAlarmAndThoseAlreadyThereKeepTheirPlaces() {
        AlarmPromQlCriteria criteria = criteria(null, null);
        String[] first = hosts(0, 95);
        String[] more = hosts(0, 110);
        PromQlAlarmContributors.Outcome some = PromQlAlarmContributors.evaluate(List.of(), returned(first), criteria,
                T0);
        PromQlAlarmContributors.Outcome many = PromQlAlarmContributors.evaluate(some.contributors(), returned(more),
                criteria, T0 + 10_000);

        assertEquals("95 time series evaluated to ALARM", some.reason());
        assertEquals(100, many.inAlarm());
        assertEquals("100+ time series evaluated to ALARM", many.reason());
        assertEquals(5, many.transitions().size());
        assertTrue(many.contributors().subList(0, 95).stream().allMatch(AlarmContributor::inAlarm));
        assertEquals(10, many.contributors().stream().filter(c -> !c.inAlarm()).count(), "the rest stay pending");
    }

    @Test
    void aContributorIdIsSixteenHexDigitsOfItsAttributesWhateverTheirOrder() {
        SortedMap<String, String> attributes = new TreeMap<>(Map.of("host", "a", "team", "checkout"));
        Map<String, String> reversed = new LinkedHashMap<>();
        reversed.put("team", "checkout");
        reversed.put("host", "a");

        String id = PromQlAlarmContributors.contributorId(attributes);

        assertTrue(id.matches("[0-9a-f]{16}"), id);
        assertEquals(id, PromQlAlarmContributors.contributorId(new TreeMap<>(reversed)));
        assertNotEquals(id, PromQlAlarmContributors.contributorId(new TreeMap<>(Map.of("host", "b", "team",
                "checkout"))));
        assertNotEquals(PromQlAlarmContributors.contributorId(new TreeMap<>(Map.of("ab", "c"))),
                PromQlAlarmContributors.contributorId(new TreeMap<>(Map.of("a", "bc"))), "names and values are apart");
        assertNotEquals(PromQlAlarmContributors.contributorId(new TreeMap<>(Map.of("a", "x\u0000b\u0000y"))),
                PromQlAlarmContributors.contributorId(new TreeMap<>(Map.of("a", "x", "b", "y"))),
                "a value holding the bytes between two labels is still one value");
        assertEquals(String.format("%016x", PromQlScan.fingerprintOf(attributes).high()), id);
    }

    private static AlarmPromQlCriteria criteria(Integer pending, Integer recovery) {
        return new AlarmPromQlCriteria("up > 1", pending, recovery);
    }

    private static String[] hosts(int from, int to) {
        String[] hosts = new String[to - from];
        for (int i = from; i < to; i++) {
            hosts[i - from] = "h" + i;
        }
        return hosts;
    }

    private static Map<String, SortedMap<String, String>> returned(String... hosts) {
        Map<String, SortedMap<String, String>> returned = new LinkedHashMap<>();
        for (String host : hosts) {
            SortedMap<String, String> attributes = new TreeMap<>(Map.of("host", host));
            returned.put(PromQlAlarmContributors.contributorId(attributes), attributes);
        }
        return returned;
    }
}
