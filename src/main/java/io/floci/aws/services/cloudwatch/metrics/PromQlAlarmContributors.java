package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.AlarmContributor;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmPromQlCriteria;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;

/**
 * One evaluation of a PromQL alarm's contributors. The guide's "PromQL alarms" page: each series the query returns is
 * a breaching contributor, which goes to {@code ALARM} once it has breached for the {@code PendingPeriod}, Prometheus's
 * {@code for}, and back to {@code OK} once it has been absent for the {@code RecoveryPeriod}, Prometheus's
 * {@code keep_firing_for}. They run as Prometheus runs an alerting rule: a contributor that is returned again stops
 * recovering, and one that stops being returned while still pending is dropped without ever having been in
 * {@code ALARM}. The guide's PromQL limits keep at most {@link #MAX_IN_ALARM} contributors in {@code ALARM}; one that
 * would go beyond them stays pending until there is room. A contributor recovering after it stopped being returned is
 * still in {@code ALARM} and counts among them, so an alarm tracks at most those and the pending series its query
 * last returned.
 */
final class PromQlAlarmContributors {

    static final int MAX_IN_ALARM = 100;
    static final String NONE_IN_ALARM = "No time series evaluated to ALARM";

    private static final HexFormat HEX = HexFormat.of();

    private PromQlAlarmContributors() {
    }

    /** A contributor that changed state in an evaluation, from {@code OK} to {@code ALARM} or back. */
    record Transition(AlarmContributor contributor, String oldState, String newState) {
    }

    /**
     * What an evaluation leaves: the contributors still tracked, those that changed state, and how many would be in
     * {@code ALARM} without the limit, which the alarm's state reason reports.
     */
    record Outcome(List<AlarmContributor> contributors, List<Transition> transitions, int breachingInAlarm) {

        long inAlarm() {
            return contributors.stream().filter(AlarmContributor::inAlarm).count();
        }

        /** The alarm's state reason: "N time series evaluated to ALARM", as the guide's PromQL limits word it. */
        String reason() {
            if (breachingInAlarm == 0) {
                return NONE_IN_ALARM;
            }
            return (breachingInAlarm > MAX_IN_ALARM ? MAX_IN_ALARM + "+" : String.valueOf(breachingInAlarm))
                    + " time series evaluated to ALARM";
        }
    }

    /**
     * The contributors after an evaluation at {@code now} that returned {@code returned}, each series's attributes by
     * its contributor id, in the order the query returned them.
     */
    static Outcome evaluate(List<AlarmContributor> previous, Map<String, SortedMap<String, String>> returned,
                            AlarmPromQlCriteria criteria, long now) {
        Map<String, AlarmContributor> tracked = new LinkedHashMap<>();
        previous.forEach(contributor -> tracked.put(contributor.id(), contributor));
        long pendingMillis = criteria.pendingSeconds() * 1000;
        long recoveryMillis = criteria.recoverySeconds() * 1000;
        List<AlarmContributor> kept = new ArrayList<>();
        List<Transition> transitions = new ArrayList<>();
        for (Map.Entry<String, SortedMap<String, String>> series : returned.entrySet()) {
            AlarmContributor contributor = tracked.remove(series.getKey());
            if (contributor == null) {
                contributor = new AlarmContributor(series.getKey(), series.getValue(),
                        AlarmContributor.PENDING, now, null, now);
            } else if (contributor.absentSince() != null) {
                contributor = new AlarmContributor(contributor.id(), contributor.attributes(), contributor.state(),
                        contributor.activeAt(), null, contributor.transitionedAt());
            }
            kept.add(contributor);
        }
        for (AlarmContributor contributor : tracked.values()) {
            if (!contributor.inAlarm()) {
                continue;
            }
            long absentSince = contributor.absentSince() == null ? now : contributor.absentSince();
            if (now - absentSince >= recoveryMillis) {
                transitions.add(new Transition(new AlarmContributor(contributor.id(), contributor.attributes(),
                        "OK", contributor.activeAt(), absentSince, now), AlarmContributor.ALARM, "OK"));
            } else {
                kept.add(new AlarmContributor(contributor.id(), contributor.attributes(), contributor.state(),
                        contributor.activeAt(), absentSince, contributor.transitionedAt()));
            }
        }
        // Those already in ALARM keep their places within the limit; the pending ones due take what is left.
        int inAlarm = (int) kept.stream().filter(AlarmContributor::inAlarm).count();
        int breachingInAlarm = inAlarm;
        for (int i = 0; i < kept.size(); i++) {
            AlarmContributor contributor = kept.get(i);
            if (contributor.inAlarm() || now - contributor.activeAt() < pendingMillis) {
                continue;
            }
            breachingInAlarm++;
            if (inAlarm < MAX_IN_ALARM) {
                AlarmContributor alarmed = new AlarmContributor(contributor.id(), contributor.attributes(),
                        AlarmContributor.ALARM, contributor.activeAt(), null, now);
                kept.set(i, alarmed);
                transitions.add(new Transition(alarmed, "OK", AlarmContributor.ALARM));
                inAlarm++;
            }
        }
        return new Outcome(kept, transitions, breachingInAlarm);
    }

    /**
     * A contributor's id: 16 hexadecimal digits, as {@code ContributorId} allows at most 16 characters and the guide's
     * sample notification shows ({@code 1d502278dcd546a1}), the first 64 bits of the fingerprint the query engine
     * identifies its series by ({@link PromQlScan#fingerprintOf}), so the same series keeps the same id from one
     * evaluation to the next, and series whose labels differ only in where a name or value ends do not share one.
     */
    static String contributorId(SortedMap<String, String> attributes) {
        return HEX.toHexDigits(PromQlScan.fingerprintOf(attributes).high());
    }
}
