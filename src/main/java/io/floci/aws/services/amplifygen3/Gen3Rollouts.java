package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplifygen3.model.Gen3Alias.Rollout;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Stage;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The schedules of the gradual rollout presets, whose percentages and minutes are in their names. */
final class Gen3Rollouts {

    static final String ALL_AT_ONCE = "ALL_AT_ONCE";
    private static final Pattern CANARY = Pattern.compile("CANARY_(\\d+)_PERCENT_(\\d+)_MINUTES");
    private static final Pattern LINEAR = Pattern.compile("LINEAR_(\\d+)_PERCENT_EVERY_(\\d+)_MINUTES?");

    private Gen3Rollouts() {
    }

    static Rollout start(String preset, String sourceId, String targetId, double now) {
        List<Stage> stages = new ArrayList<>();
        Matcher canary = CANARY.matcher(preset);
        Matcher linear = LINEAR.matcher(preset);
        if (canary.matches()) {
            stages.add(new Stage(Integer.parseInt(canary.group(1)), now));
            stages.add(new Stage(100, now + 60 * Integer.parseInt(canary.group(2))));
        } else if (linear.matches()) {
            int step = Integer.parseInt(linear.group(1));
            for (int weight = step; weight <= 100; weight += step) {
                stages.add(new Stage(weight, now + 60 * Integer.parseInt(linear.group(2)) * stages.size()));
            }
        } else {
            throw new IllegalArgumentException("Not a gradual preset: " + preset);
        }
        return new Rollout(Rollout.IN_PROGRESS, sourceId, targetId, List.copyOf(stages), now, null);
    }
}
