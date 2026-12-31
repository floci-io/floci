package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * What a request will make and use, as the handler that serves it says while it serves it as a dry run: each record
 * it would store, as it would store it, and each record it holds that it would use, given before the dry run stops,
 * once everything the request is refused for is checked and before anything is stored. Its authorization reads them
 * where the request-resources table says the action makes or uses a type ({@code made}, {@code used},
 * {@code inheritedAs}), each record being of the type whose botocore shape its class is named as
 * ({@code recordShapes}). A handler names no action and no type: it tells what it does.
 */
public final class PlannedResources {

    private static final ThreadLocal<Builder> CAPTURE = new ThreadLocal<>();

    private PlannedResources() {
    }

    /**
     * A record a request makes, and whether the request's own parameters define it ({@code defined}: a volume of a
     * device a fleet's override maps) rather than what it takes from a thing it names or a default does.
     */
    public record Made(Object record, boolean defined) {
    }

    /**
     * A launch a request makes from a thing it names, whose resources the table checks as another action
     * ({@code inheritedAs}): what names the thing, read by the botocore names of the members naming it
     * ({@link RecordMembers}: a fleet config's launch template id, name and version), what the launch takes from it,
     * read as its fields, and the records the launch makes and those it uses.
     */
    public record Launch(JsonNode thing, JsonNode parameters, List<Made> made, List<Object> used) {
    }

    /** What a request makes and uses, its launches' included, and each launch it makes from a thing it names. */
    public record Plan(List<Made> made, List<Object> used, List<Launch> launches) {

        /** A request that makes and uses nothing, or whose handler does not say. */
        public static final Plan NONE = new Plan(List.of(), List.of(), List.of());
    }

    /**
     * What {@code dryRun} says it makes and uses: the dry run of a request through its handler, which stops with
     * {@code DryRunOperation}, or with the error the request is refused with, having said what it would make by then.
     */
    public static Plan capture(Runnable dryRun) {
        Builder previous = CAPTURE.get();
        Builder builder = new Builder();
        CAPTURE.set(builder);
        try {
            dryRun.run();
        } catch (AwsException expected) {
            // Where a dry run ends, with DryRunOperation or the request's own error: what it said stands.
        } finally {
            if (previous == null) {
                CAPTURE.remove();
            } else {
                CAPTURE.set(previous);
            }
        }
        return builder.plan();
    }

    /** Whether a handler is being asked what its request makes and uses ({@link #capture}). */
    public static boolean capturing() {
        return CAPTURE.get() != null;
    }

    /** Tells, while {@link #capturing}, that the request makes {@code record}, as it would store it. */
    public static void made(Object record) {
        made(record, false);
    }

    /** As {@link #made(Object)}, {@code defined} where the request's own parameters define it. */
    public static void made(Object record, boolean defined) {
        Builder builder = CAPTURE.get();
        if (builder != null) {
            builder.made.add(new Made(record, defined));
        }
    }

    /** Tells, while {@link #capturing}, that the request uses {@code record}, a resource held before it. */
    public static void used(Object record) {
        Builder builder = CAPTURE.get();
        if (builder != null) {
            builder.used.add(record);
        }
    }

    /**
     * Tells, while {@link #capturing}, of a launch the request makes from a thing {@code thing} names, taking
     * {@code taken} from it: what {@code dryRun}, the launch's own dry run, says it makes and uses, each record
     * {@code defined} accepts being defined by the request's own parameters; null for a launch the request does not
     * reach, which makes nothing.
     */
    public static void launch(Object thing, Object taken, Predicate<Object> defined, Runnable dryRun) {
        Builder parent = CAPTURE.get();
        if (parent == null) {
            return;
        }
        Builder builder = new Builder();
        if (dryRun != null) {
            CAPTURE.set(builder);
            try {
                dryRun.run();
            } catch (AwsException expected) {
                // The launch's dry run ends as the request's does.
            } finally {
                CAPTURE.set(parent);
            }
        }
        List<Made> made = builder.made.stream()
                .map(each -> new Made(each.record(), each.defined() || defined.test(each.record()))).toList();
        parent.launches.add(new Launch(RecordMembers.tree(thing), RecordMembers.tree(taken), made,
                List.copyOf(builder.used)));
    }

    /** What a capture has been told so far. */
    private static final class Builder {

        private final List<Made> made = new ArrayList<>();
        private final List<Object> used = new ArrayList<>();
        private final List<Launch> launches = new ArrayList<>();

        private Plan plan() {
            List<Made> allMade = new ArrayList<>(made);
            List<Object> allUsed = new ArrayList<>(used);
            for (Launch launch : launches) {
                allMade.addAll(launch.made());
                allUsed.addAll(launch.used());
            }
            return new Plan(List.copyOf(allMade), List.copyOf(allUsed), List.copyOf(launches));
        }
    }
}
