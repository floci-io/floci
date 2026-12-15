package io.floci.aws.services.emr;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrErrorDetail;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import io.floci.aws.services.emr.model.EmrStep;
import tools.jackson.databind.JsonNode;

import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A cluster's and its steps' lifecycle, as the Management Guide gives it in "Understanding the cluster
 * lifecycle" and "Running steps to process data". A cluster is STARTING, then BOOTSTRAPPING, then
 * RUNNING while it runs its steps, in the order they were added and at most its StepConcurrencyLevel
 * at a time, then WAITING, or TERMINATING and TERMINATED when it ends after them. Each change falls due
 * at a time worked out from three durations and the times already recorded, and {@link #advance} makes
 * every change due by a given time, in the order they fall due, queuing the event of each state the
 * guide's event tables report. With the durations at 0, every change falls due at the time of the call
 * that leads to it. Without a {@link StepExecution} nothing runs and a step completes by time; with one,
 * a step runs for real, and ends, COMPLETED or FAILED, when {@link #stepEnded} says so. Likewise, with a
 * {@link BootstrapExecution} a cluster with bootstrap actions runs them for real, and is BOOTSTRAPPING until
 * {@link #bootstrapEnded} says they are done. A WAITING cluster with an AutoTerminationPolicy ends once it has been
 * idle for the policy's idle timeout.
 */
final class EmrClusterLifecycle {

    static final String STARTING = "STARTING";
    static final String BOOTSTRAPPING = "BOOTSTRAPPING";
    static final String PROVISIONING = "PROVISIONING";
    static final String RUNNING = "RUNNING";
    static final String RESIZING = "RESIZING";
    static final String WAITING = "WAITING";
    static final String TERMINATING = "TERMINATING";
    static final String TERMINATED = "TERMINATED";
    static final String PENDING = "PENDING";
    // The ActionOnFailure of a step that names none.
    static final String DEFAULT_ACTION_ON_FAILURE = "TERMINATE_CLUSTER";
    static final String COMPLETED = "COMPLETED";
    static final String CANCEL_PENDING = "CANCEL_PENDING";
    static final String CANCELLED = "CANCELLED";
    static final String FAILED = "FAILED";
    static final String TERMINATED_WITH_ERRORS = "TERMINATED_WITH_ERRORS";
    // FailureDetails.Reason: "In the case where the service cannot successfully determine the root cause of
    // the failure, it returns "Unknown Error" as a reason." Floci never determines it.
    private static final String UNKNOWN_ERROR = "Unknown Error";
    private static final String STEP_FAILURE = "STEP_FAILURE";
    static final String BOOTSTRAP_FAILURE = "BOOTSTRAP_FAILURE";
    static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    // "If a cluster terminates because of a failure, ... the cluster state is set to TERMINATED_WITH_ERRORS."
    private static final Set<String> FAILURES = Set.of(STEP_FAILURE, BOOTSTRAP_FAILURE, INTERNAL_ERROR);
    // The reason a cluster a failed step ends gives: the console's for a Snowplow cluster on its forum, and
    // mrjob's mock EMR.
    private static final String SHUT_DOWN_AS_STEP_FAILED = "Shut down as step failed";
    private static final Pattern RELEASE_LABEL = Pattern.compile("emr-(\\d{1,6})\\.(\\d{1,6})(?:\\..*)?");
    // The code of a termination someone asked for: TerminateJobFlows', and an AutoTerminationPolicy's, set ahead.
    static final String USER_REQUEST = "USER_REQUEST";
    // No source gives AWS's reason for an auto-termination; this wording is Floci's.
    static final String IDLE_TIMED_OUT = "The cluster was idle for its auto-termination policy's idle timeout.";
    // "Idle timeout defaults to 60 minutes (one hour) when you don't specify an amount."
    static final long DEFAULT_IDLE_TIMEOUT_SECONDS = Duration.ofHours(1).toSeconds();
    // How often what keeps a cluster busy on its primary node is looked at, and how far back the first look counts a UI
    // used or isbusy touched: its auto-termination metrics are emitted "at a one-minute granularity".
    static final Duration ON_CLUSTER_SAMPLE = Duration.ofMinutes(1);
    // "HDFS utilization is below 10%" is one of the guide's criteria of idleness.
    private static final double HDFS_BUSY_SHARE = 0.10;
    // "In the following AWS Regions, Amazon EMR auto-termination is available with Amazon EMR 6.14.0 and higher", and
    // managed scaling in the same ones.
    private static final Set<String> FROM_6_14 = Set.of(
            "ap-east-2", "ap-southeast-4", "ap-southeast-5", "ap-southeast-6", // partition-literal: the guide's list
            "ap-southeast-7", "ca-west-1", "eu-south-2", "mx-central-1"); // partition-literal: the guide's list

    private final Duration startup;
    private final Duration stepRun;
    private final Duration termination;
    private final EmrEventPublisher events;
    // Null when steps complete by time.
    private final StepExecution execution;
    // Null when a cluster's bootstrap actions are done by time.
    private final BootstrapExecution bootstrapping;
    private final OtherWork otherWork;

    /**
     * Runs the steps a cluster starts, in the {@code docker} runner mode. Each call only sets work going
     * and returns: a step's end comes back later through {@link #stepEnded}, never from inside the call.
     */
    interface StepExecution {

        /** {@code step} of {@code cluster} has just gone RUNNING. */
        void start(EmrCluster cluster, EmrStep step, String region);

        /**
         * {@code cluster}'s bootstrap is done and it runs or waits for steps, as its applications are up on EMR; what
         * this sets going runs once the change is stored.
         */
        void ready(EmrCluster cluster, String region);

        /**
         * {@code step}, which was RUNNING, has just been cancelled: with {@code terminateProcess} its process is killed
         * at once, and else sent SIGTERM and left to end.
         */
        void stop(EmrStep step, boolean terminateProcess);
    }

    /**
     * Runs the bootstrap actions of the clusters that have some, in the {@code docker} runner mode. Each call
     * only sets work going and returns: their end comes back later through {@link #bootstrapEnded}.
     */
    interface BootstrapExecution {

        /** {@code cluster}, which has bootstrap actions, has just gone BOOTSTRAPPING. */
        void start(EmrCluster cluster, String region);

        /** {@code cluster} is ending while its bootstrap actions still run. */
        void stop(EmrCluster cluster);
    }

    /**
     * The work a cluster has in hand besides its steps, which keeps it from being idle for its AutoTerminationPolicy:
     * the notebook executions run on it, and its sessions.
     */
    interface OtherWork {

        /** What {@link #endsAt} gives while some of it runs until it says it is done. */
        Instant IN_HAND = Instant.MAX;

        /**
         * When the cluster's other work last ended, or ends by time, which may be past; {@link #IN_HAND} while some of
         * it runs until it says it is done; null where it has had none.
         */
        Instant endsAt(EmrCluster cluster);

        /**
         * When a look at what runs on the cluster last found it idle, where its idle timeout ends it only once a look
         * at or after the end has: {@link Instant#MIN} where none has yet; null where no look is needed.
         */
        default Instant foundIdleAt(EmrCluster cluster) {
            return null;
        }
    }

    EmrClusterLifecycle(int startupDelaySeconds, int stepDurationSeconds, int terminationDelaySeconds,
                        EmrEventPublisher events, StepExecution execution, BootstrapExecution bootstrapping,
                        OtherWork otherWork) {
        this.startup = seconds("cluster-startup-delay-seconds", startupDelaySeconds);
        this.stepRun = seconds("step-duration-seconds", stepDurationSeconds);
        this.termination = seconds("cluster-termination-delay-seconds", terminationDelaySeconds);
        this.events = events;
        this.execution = execution;
        this.bootstrapping = bootstrapping;
        this.otherWork = otherWork;
    }

    private static Duration seconds(String setting, int value) {
        if (value < 0) {
            throw new IllegalArgumentException("floci.services.emr." + setting + " must not be negative: " + value);
        }
        return Duration.ofSeconds(value);
    }

    /** A new cluster, STARTING at {@code now}, with its steps PENDING. */
    void start(EmrCluster cluster, Instant now, String region) {
        cluster.setState(STARTING);
        instancesFollow(cluster);
        cluster.setCreationDateTime(now);
        events.queue(events.clusterStateChange(cluster, STARTING, now), region);
        submit(cluster, cluster.getSteps(), now, region);
    }

    /**
     * {@code steps}, already on the cluster's list, added at {@code now}: "The state of all steps is set
     * to PENDING", and a cluster that is ready starts what it has room for. Adding none changes nothing.
     */
    void submit(EmrCluster cluster, List<EmrStep> steps, Instant now, String region) {
        if (steps.isEmpty()) {
            return;
        }
        for (EmrStep step : steps) {
            step.setState(PENDING);
            step.setCreationDateTime(now);
            if (step.getActionOnFailure() == null) {
                step.setActionOnFailure(DEFAULT_ACTION_ON_FAILURE);
            }
            events.queue(events.stepStatusChange(cluster, step, PENDING), region);
        }
        if (RUNNING.equals(cluster.getState()) || WAITING.equals(cluster.getState())) {
            runSteps(cluster, now, region);
        }
    }

    /**
     * Ends the cluster for {@code code}: TERMINATING from {@code now}, then TERMINATED. TerminateJobFlows:
     * "When a job flow is shut down, any step not yet completed is canceled".
     */
    void terminate(EmrCluster cluster, String code, String message, Instant now, String region) {
        // Its bootstraps stop: the primary node's and its nodes', or, past BOOTSTRAPPING, those of the nodes a resize
        // added, which run where its own ran in a container.
        if (BOOTSTRAPPING.equals(cluster.getState()) ? !bootstrapTimed(cluster)
                : bootstrapping != null && cluster.getBootstrapImage() != null) {
            bootstrapping.stop(cluster);
        }
        cluster.setState(TERMINATING);
        instancesFollow(cluster);
        cluster.setStateChangeReasonCode(code);
        cluster.setStateChangeMessage(message);
        cluster.setTerminatingDateTime(now);
        for (EmrStep step : cluster.getSteps()) {
            if (PENDING.equals(step.getState()) || holdsAPlace(step)) {
                cancelStep(cluster, step, now, region);
            }
        }
    }

    /**
     * CancelSteps for one step: null once its cancel is under way, or why it cannot be. CancelSteps: "When you
     * use Amazon EMR releases 5.28.0 and later, you can cancel steps that are in a PENDING or RUNNING state",
     * and it "is idempotent but asynchronous". A RUNNING step whose driver runs is CANCEL_PENDING, "cancelled
     * at Time and is pending cancellation" as the guide's step events put it, until its driver is gone
     * ({@link #stepEnded}), and keeps its place among the running steps meanwhile: "Canceling a running step does
     * not allow a pending step to start running, assuming no change to stepConcurrencyLevel". One that completes
     * by time, nothing running it, is CANCELLED at once and makes room for the next PENDING one.
     *
     * <p>The Management Guide's "Cancel steps": with {@code SEND_INTERRUPT}, the default, "EMR sends a SIGTERM signal
     * to the step", which may catch it "to terminate descendant step processes or wait for them to complete"; with
     * {@code TERMINATE_PROCESS} ({@code terminateProcess}) "EMR sends a SIGKILL signal to the step and all its
     * descendant processes which terminates them immediately". A step whose SEND_INTERRUPT cancel is pending is
     * killed by a TERMINATE_PROCESS one.
     */
    String cancel(EmrCluster cluster, EmrStep step, Instant now, String region, boolean terminateProcess) {
        if (CANCEL_PENDING.equals(step.getState())) {
            if (terminateProcess && step.isInterrupted()) {
                step.setInterrupted(false);
                execution.stop(step, true);
            }
            return null;
        }
        boolean running = RUNNING.equals(step.getState()) && cancelsRunningSteps(cluster.getReleaseLabel());
        if (!running && !PENDING.equals(step.getState())) {
            return "Step is not in a cancellable state: " + step.getState();
        }
        if (running && !timed(step)) {
            step.setState(CANCEL_PENDING);
            step.setInterrupted(!terminateProcess);
            events.queue(events.stepCancelPending(cluster, step, now), region);
            execution.stop(step, terminateProcess);
            return null;
        }
        cancelStep(cluster, step, now, region);
        if (running) {
            runSteps(cluster, now, region);
        }
        return null;
    }

    /**
     * The cluster's StepConcurrencyLevel changed: a RUNNING cluster starts what it now has room for. A
     * lower level lets the steps already running complete, as the guide says EMR does.
     */
    void concurrencyChanged(EmrCluster cluster, Instant now, String region) {
        if (RUNNING.equals(cluster.getState())) {
            runSteps(cluster, now, region);
        }
    }

    /**
     * Makes every change due by {@code now}, in the order they fall due; true when there was one. A waiting cluster
     * whose idle timeout's end waits for a look at its work stays waiting until a look then has found it idle.
     */
    boolean advance(EmrCluster cluster, Instant now, String region) {
        boolean changed = false;
        Instant due;
        while ((due = nextChange(cluster, region)) != null && !due.isAfter(now)) {
            if (WAITING.equals(cluster.getState())) {
                Instant foundIdle = otherWork.foundIdleAt(cluster);
                if (foundIdle != null && foundIdle.isBefore(due)) {
                    break;
                }
            }
            change(cluster, due, region);
            changed = true;
        }
        return changed;
    }

    /** When the cluster, in {@code region}, has its next change fall due, or null while it waits for a call. */
    Instant nextChange(EmrCluster cluster, String region) {
        return switch (cluster.getState()) {
            case STARTING -> cluster.getCreationDateTime().plus(startup.dividedBy(2));
            case BOOTSTRAPPING -> bootstrapTimed(cluster) ? cluster.getCreationDateTime().plus(startup) : null;
            case RUNNING -> cluster.getSteps().stream()
                    .filter(step -> RUNNING.equals(step.getState()) && timed(step))
                    .map(step -> step.getStartDateTime().plus(stepRun))
                    .min(Comparator.naturalOrder())
                    .orElse(null);
            case WAITING -> idleTimeoutEnd(cluster, region);
            case TERMINATING -> cluster.getTerminatingDateTime().plus(termination);
            default -> null;
        };
    }

    /**
     * When a WAITING cluster's AutoTerminationPolicy ends it: "When a cluster's idle time equals the IdleTimeout value
     * in your auto-termination policy, Amazon EMR terminates the cluster". Its idle time counts from the latest of
     * when it was ready, when its last step ended, when its other work last ended, and when its policy was last put,
     * Floci's reading of the guide's "Amazon EMR checks for continuous cluster idleness" with metrics it emits "when
     * you enable auto-termination". Null where it has no policy, its release has no auto-termination, or other work of
     * it runs until it says it is done.
     */
    private Instant idleTimeoutEnd(EmrCluster cluster, String region) {
        if (!endsWhenIdle(cluster, region)) {
            return null;
        }
        long timeout = idleTimeoutSeconds(cluster.getAutoTerminationPolicy());
        Instant otherEnds = otherWork.endsAt(cluster);
        if (OtherWork.IN_HAND.equals(otherEnds)) {
            return null;
        }
        Instant since = latest(latest(cluster.getReadyDateTime(), cluster.getAutoTerminationSince()), otherEnds);
        for (EmrStep step : cluster.getSteps()) {
            since = latest(since, step.getEndDateTime());
        }
        return since == null ? null : since.plusSeconds(timeout);
    }

    /** The later of two times, either of which may be null. */
    static Instant latest(Instant first, Instant second) {
        if (first == null) {
            return second;
        }
        return second == null || first.isAfter(second) ? first : second;
    }

    /**
     * The idle timeout, in seconds, of an AutoTerminationPolicy, raw JSON: its IdleTimeout, else an hour, as "Idle
     * timeout defaults to 60 minutes (one hour) when you don't specify an amount"; null for no policy. A fraction,
     * which only a policy kept before IdleTimeout was refused one could hold, is rounded up, so the cluster is never
     * idle for less than it asked.
     */
    static Long idleTimeoutSeconds(String policy) {
        if (policy == null) {
            return null;
        }
        JsonNode idle = EmrService.SNAPSHOT_MAPPER.readTree(policy).path("IdleTimeout");
        return JsonNodes.canConvertToLong(idle)
                ? JsonNodes.decimalValue(idle).setScale(0, RoundingMode.CEILING).longValue()
                : DEFAULT_IDLE_TIMEOUT_SECONDS;
    }

    /**
     * Whether a cluster of that release, in that Region, has auto-termination: it is "available with Amazon EMR 5.30.0
     * and 6.1.0 and higher", and in some Regions only "with Amazon EMR 6.14.0 and higher". A release label of another
     * form, such as the AWS runtime for Apache Spark's, has it.
     */
    static boolean autoTerminates(String releaseLabel, String region) {
        return from530And610(releaseLabel, region);
    }

    /**
     * Whether a cluster of that release, in that Region, has managed scaling: "With Amazon EMR versions 5.30.0 and
     * higher (except for Amazon EMR 6.0.0)", and in the Regions where auto-termination comes with 6.14.0, "Amazon EMR
     * managed scaling is available with Amazon EMR 6.14.0 and higher" too. A release label of another form has it.
     */
    static boolean scalesManaged(String releaseLabel, String region) {
        return from530And610(releaseLabel, region);
    }

    // From 5.30.0 and 6.1.0, or from 6.14.0 in the Regions that have it only from then.
    private static boolean from530And610(String releaseLabel, String region) {
        if (region != null && FROM_6_14.contains(region)) {
            return EmrService.releaseAtLeast(releaseLabel, 6, 14, 0);
        }
        return EmrService.releaseAtLeast(releaseLabel, 6, 1, 0) || EmrService.releaseAtLeast(releaseLabel, 5, 30, 0)
                && !EmrService.releaseAtLeast(releaseLabel, 6, 0, 0);
    }

    /**
     * Whether the cluster's AutoTerminationPolicy ends it once it is idle long enough: it has one its release has in
     * {@code region}, the Region it is in, which for a cluster stored without one is the Region it is found in.
     */
    static boolean endsWhenIdle(EmrCluster cluster, String region) {
        return cluster.getAutoTerminationPolicy() != null && autoTerminates(cluster.getReleaseLabel(), region);
    }

    /**
     * Whether what was found on a cluster's primary node at {@code lookedAt} keeps it busy, by the guide's criteria for
     * its release: on every release with auto-termination, a YARN application pending or running; from 5.34.0 and
     * 6.4.0 also HDFS "utilization" of 10% or more and an on-cluster application UI used since the look before, at
     * {@code lookedBefore}; and from 6.4.0 the isbusy file touched since then too, by the node's own clock, whose
     * whole seconds are allowed for.
     */
    static boolean busyOnCluster(String releaseLabel, ClusterStorage.OnClusterWork work, Instant interfaceUsed,
                                 Instant lookedBefore, Instant lookedAt) {
        if (work.yarnApplications() > 0) {
            return true;
        }
        if (!idleByEveryCriterion(releaseLabel)) {
            return false;
        }
        Duration sinceBefore = Duration.between(lookedBefore, lookedAt).plusSeconds(1);
        return work.hdfsUsed() >= HDFS_BUSY_SHARE
                || interfaceUsed != null && !interfaceUsed.isBefore(lookedBefore)
                || hasIsBusyFile(releaseLabel) && work.isBusyAge() != null
                        && work.isBusyAge().compareTo(sinceBefore) <= 0;
    }

    // Whether a cluster of that release is idle by every criterion of the guide's, "Amazon EMR versions 5.34.0 and
    // later, and 6.4.0 and later"; on earlier ones, only its YARN applications and Spark jobs count.
    private static boolean idleByEveryCriterion(String releaseLabel) {
        return EmrService.releaseAtLeast(releaseLabel, 6, 4, 0) || EmrService.releaseAtLeast(releaseLabel, 5, 34, 0)
                && !EmrService.releaseAtLeast(releaseLabel, 6, 0, 0);
    }

    // "Amazon EMR versions 6.4.0 and later support an on-cluster file for detecting activity on the primary node".
    private static boolean hasIsBusyFile(String releaseLabel) {
        return EmrService.releaseAtLeast(releaseLabel, 6, 4, 0);
    }

    private void change(EmrCluster cluster, Instant at, String region) {
        switch (cluster.getState()) {
            case STARTING -> {
                cluster.setState(BOOTSTRAPPING);
                // Its instances are up before its bootstrap actions run on them.
                instancesFollow(cluster);
                if (bootstrapping != null && cluster.getBootstrapActions() != null) {
                    cluster.setBootstrapInContainer(true);
                    bootstrapping.start(cluster, region);
                }
            }
            case BOOTSTRAPPING -> ready(cluster, at, region);
            // Termination protection does not keep it up, Floci's reading: as with termination after its steps, "Amazon
            // EMR ignores the termination protection".
            case WAITING -> terminate(cluster, USER_REQUEST, IDLE_TIMED_OUT, at, region);
            case RUNNING -> {
                for (EmrStep step : cluster.getSteps()) {
                    if (RUNNING.equals(step.getState()) && timed(step)
                            && !step.getStartDateTime().plus(stepRun).isAfter(at)) {
                        step.setState(COMPLETED);
                        step.setEndDateTime(at);
                        events.queue(events.stepStatusChange(cluster, step, COMPLETED), region);
                    }
                }
                runSteps(cluster, at, region);
            }
            case TERMINATING -> {
                String ended = FAILURES.contains(cluster.getStateChangeReasonCode())
                        ? TERMINATED_WITH_ERRORS : TERMINATED;
                cluster.setState(ended);
                cluster.setEndDateTime(at);
                releaseInstanceCapacity(cluster);
                events.queue(events.clusterStateChange(cluster, ended, at), region);
            }
            default -> throw new IllegalStateException("Nothing falls due for a " + cluster.getState() + " cluster");
        }
    }

    /**
     * The bootstrap actions a cluster ran for real have ended: when {@code failureCode} is null they all
     * succeeded and left {@code image}, which its steps run in, and the cluster is ready to run them;
     * otherwise the cluster ends, for {@code failureCode} and {@code message}, with {@code errorDetails} as
     * its Status.ErrorDetails.
     */
    void bootstrapEnded(EmrCluster cluster, String image, String failureCode, String message,
                        List<EmrErrorDetail> errorDetails, Instant at, String region) {
        cluster.setBootstrapInContainer(false);
        if (failureCode != null) {
            cluster.setErrorDetails(new ArrayList<>(errorDetails));
            terminate(cluster, failureCode, message, at, region);
            return;
        }
        cluster.setBootstrapImage(image);
        ready(cluster, at, region);
    }

    // Bootstrapping is done: the cluster runs its steps.
    private void ready(EmrCluster cluster, Instant at, String region) {
        cluster.setReadyDateTime(at);
        cluster.setState(RUNNING);
        instancesFollow(cluster);
        runSteps(cluster, at, region);
        if (execution != null && (RUNNING.equals(cluster.getState()) || WAITING.equals(cluster.getState()))) {
            execution.ready(cluster, region);
        }
    }

    /**
     * Starts PENDING steps in the order they were added while the cluster has room: "pending steps in
     * queue transition to running state in the order they were submitted". With none left, the
     * cluster is done.
     */
    private void runSteps(EmrCluster cluster, Instant at, String region) {
        long running = cluster.getSteps().stream().filter(EmrClusterLifecycle::holdsAPlace).count();
        // The model allows 1 to 256; Floci stores any level it is given, and a lower one would never start a step.
        int level = Math.max(1, cluster.getStepConcurrencyLevel());
        List<EmrStep> started = new ArrayList<>();
        for (EmrStep step : cluster.getSteps()) {
            if (running >= level) {
                break;
            }
            if (PENDING.equals(step.getState())) {
                step.setState(RUNNING);
                step.setStartDateTime(at);
                step.setRunInContainer(execution != null);
                events.queue(events.stepStatusChange(cluster, step, RUNNING), region);
                started.add(step);
                running++;
            }
        }
        if (running > 0) {
            // A WAITING cluster's "ready to run steps" no longer holds; no source gives a RUNNING one's reason.
            cluster.setState(RUNNING);
            cluster.setStateChangeReasonCode(null);
            cluster.setStateChangeMessage(null);
        } else {
            finish(cluster, at, region);
        }
        if (execution != null) {
            started.forEach(step -> execution.start(cluster, step, region));
        }
    }

    /**
     * A step run for real has ended: COMPLETED when {@code failure} is null, otherwise FAILED, with
     * {@code failure} as its FailureDetails message, and its ActionOnFailure taken. A CANCEL_PENDING one is
     * CANCELLED, however its driver ended, and takes no action: "Canceling a running step does not trigger the
     * step ActionOnFailure". Either way the cluster goes on as it would once a step is done.
     */
    void stepEnded(EmrCluster cluster, EmrStep step, String failure, Instant at, String region) {
        if (CANCEL_PENDING.equals(step.getState())) {
            // Its driver has ended, so there is nothing left to kill.
            step.setInterrupted(false);
            cancelStep(cluster, step, at, region);
            runSteps(cluster, at, region);
            return;
        }
        step.setEndDateTime(at);
        if (failure == null) {
            step.setState(COMPLETED);
            events.queue(events.stepStatusChange(cluster, step, COMPLETED), region);
            runSteps(cluster, at, region);
            return;
        }
        step.setState(FAILED);
        step.setFailureReason(UNKNOWN_ERROR);
        step.setFailureMessage(failure);
        events.queue(events.stepStatusChange(cluster, step, FAILED), region);
        actOnFailure(cluster, step, at, region);
    }

    /**
     * A failed step's ActionOnFailure, as the API reference's Step and the Management Guide give it.
     * TERMINATE_CLUSTER (TERMINATE_JOB_FLOW before it) ends the cluster, unless it is set to wait after
     * its steps and protected from termination: then it "continues". CANCEL_AND_WAIT "Cancels any pending
     * steps and returns the cluster to the WAITING state", and on a cluster set to end after its steps
     * "the cluster terminates without executing subsequent steps". CONTINUE "Continues to the next step in
     * the queue". "If the step concurrency level of a cluster is greater than one, step ActionOnFailure
     * feature will not activate", and with level 1 but other steps still running (the level was lowered
     * while they ran) "TERMINATE_CLUSTER ActionOnFailure may activate, but CANCEL_AND_WAIT ActionOnFailure
     * will not".
     */
    private void actOnFailure(EmrCluster cluster, EmrStep step, Instant at, String region) {
        String action = step.getActionOnFailure();
        boolean activates = cluster.getStepConcurrencyLevel() <= 1;
        boolean terminates = "TERMINATE_CLUSTER".equals(action) || "TERMINATE_JOB_FLOW".equals(action);
        if (activates && terminates && (cluster.isAutoTerminate() || !cluster.isTerminationProtected())) {
            terminate(cluster, STEP_FAILURE, SHUT_DOWN_AS_STEP_FAILED, at, region);
            return;
        }
        // The failed step is FAILED by now; one whose cancel is pending still runs until its driver is gone.
        boolean othersRunning = cluster.getSteps().stream().anyMatch(EmrClusterLifecycle::holdsAPlace);
        if (activates && "CANCEL_AND_WAIT".equals(action) && !othersRunning) {
            if (cluster.isAutoTerminate()) {
                terminate(cluster, STEP_FAILURE, SHUT_DOWN_AS_STEP_FAILED, at, region);
                return;
            }
            for (EmrStep pending : cluster.getSteps()) {
                if (PENDING.equals(pending.getState())) {
                    cancelStep(cluster, pending, at, region);
                }
            }
        }
        runSteps(cluster, at, region);
    }

    /**
     * The cluster has no step left to run: it waits for more, or, set to end after its steps, ends
     * without waiting. One created without steps waits either way.
     */
    private void finish(EmrCluster cluster, Instant at, String region) {
        if (cluster.isAutoTerminate() && !cluster.getSteps().isEmpty()) {
            terminate(cluster, "ALL_STEPS_COMPLETED", "All steps completed.", at, region);
            return;
        }
        cluster.setState(WAITING);
        cluster.setStateChangeReasonCode(cluster.getSteps().isEmpty() ? null : "ALL_STEPS_COMPLETED");
        cluster.setStateChangeMessage("Cluster ready to run steps.");
        events.queue(events.clusterStateChange(cluster, WAITING, at), region);
    }

    private void cancelStep(EmrCluster cluster, EmrStep step, Instant at, String region) {
        // Running, or left to end after a SIGTERM: a step its cluster's end cancels has its process killed.
        boolean going = RUNNING.equals(step.getState()) || step.isInterrupted();
        step.setState(CANCELLED);
        step.setInterrupted(false);
        step.setEndDateTime(at);
        events.queue(events.stepStatusChange(cluster, step, CANCELLED), region);
        if (going && !timed(step)) {
            execution.stop(step, true);
        }
    }

    /**
     * Whether a RUNNING step completes by time: every step without a {@link StepExecution}, including one
     * a {@code docker} runner mode started before a restart into the {@code immediate} one.
     */
    private boolean timed(EmrStep step) {
        return execution == null || !step.isRunInContainer();
    }

    /**
     * Whether a BOOTSTRAPPING cluster is done by time: every one without a {@link BootstrapExecution} or
     * without bootstrap actions, including one a {@code docker} runner mode started before a restart into the
     * {@code immediate} one.
     */
    private boolean bootstrapTimed(EmrCluster cluster) {
        return bootstrapping == null || !cluster.isBootstrapInContainer();
    }

    /** Whether {@code step} takes one of its cluster's StepConcurrencyLevel places: RUNNING, or CANCEL_PENDING. */
    static boolean holdsAPlace(EmrStep step) {
        return RUNNING.equals(step.getState()) || CANCEL_PENDING.equals(step.getState());
    }

    /** TERMINATED, or TERMINATED_WITH_ERRORS: the cluster has ended. */
    static boolean isTerminated(String state) {
        return TERMINATED.equals(state) || TERMINATED_WITH_ERRORS.equals(state);
    }

    /**
     * The state a cluster's instance groups and fleets are in while it is in {@code clusterState}, Floci's reading, as
     * no source says when theirs apply: PROVISIONING while it starts, as the guide's events have an instance fleet's
     * "Provisioning ... is complete" end it, then BOOTSTRAPPING, RUNNING while it runs or waits, and TERMINATING as
     * it ends; TERMINATED once it has (see releaseInstanceCapacity).
     */
    static String instancesState(String clusterState) {
        return switch (clusterState) {
            case STARTING -> PROVISIONING;
            case BOOTSTRAPPING -> BOOTSTRAPPING;
            case TERMINATING -> TERMINATING;
            default -> RUNNING;
        };
    }

    /**
     * An instance group in {@code state}: none of its instances running while they are provisioned, every one it asks
     * for from its cluster's bootstrap on, which runs on them; as it ends they run until they are gone.
     */
    static void groupIn(EmrInstanceGroup group, String state) {
        group.setState(state);
        group.setResizeStartDateTime(null);
        if (PROVISIONING.equals(state)) {
            group.setRunningInstanceCount(0);
        } else if (!TERMINATING.equals(state)) {
            group.setRunningInstanceCount(group.getRequestedInstanceCount());
        }
    }

    /** An instance fleet in {@code state}, its capacity provisioned as {@link #groupIn} has a group's instances run. */
    static void fleetIn(EmrInstanceFleet fleet, String state) {
        fleet.setState(state);
        fleet.setResizeStartDateTime(null);
        if (PROVISIONING.equals(state)) {
            fleet.setProvisionedOnDemandCapacity(0);
            fleet.setProvisionedSpotCapacity(0);
        } else if (!TERMINATING.equals(state)) {
            fleet.setProvisionedOnDemandCapacity(fleet.getTargetOnDemandCapacity());
            fleet.setProvisionedSpotCapacity(fleet.getTargetSpotCapacity());
        }
    }

    // The cluster's instance groups and fleets, but those that have ended, in the state its own puts them in; one
    // RESIZING stays so while its cluster runs or waits, until its resize ends.
    private static void instancesFollow(EmrCluster cluster) {
        String state = instancesState(cluster.getState());
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            if (!TERMINATED.equals(group.getState()) && !stillResizing(group.getState(), state)) {
                groupIn(group, state);
            }
        }
        for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
            if (!TERMINATED.equals(fleet.getState()) && !stillResizing(fleet.getState(), state)) {
                fleetIn(fleet, state);
            }
        }
    }

    private static boolean stillResizing(String instancesState, String clusterInstancesState) {
        return RESIZING.equals(instancesState) && RUNNING.equals(clusterInstancesState);
    }

    /**
     * Starts the resize of each of the cluster's instance groups and fleets that runs and asks for other instances than
     * it has, as a resize just asked: RESIZING from {@code at}, its instances as they are until {@link #resized} ends
     * it, queuing the guide's event of the resize started. True where one started.
     */
    boolean resizing(EmrCluster cluster, Instant at, String region) {
        boolean started = false;
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            if (resizeToStart(group)) {
                group.setState(RESIZING);
                group.setResizeStartDateTime(at);
                events.queue(events.instanceGroupResizing(cluster, group, at), region);
                started = true;
            }
        }
        for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
            if (resizeToStart(fleet)) {
                fleet.setState(RESIZING);
                fleet.setResizeStartDateTime(at);
                events.queue(events.instanceFleetResizing(cluster, fleet, at), region);
                started = true;
            }
        }
        return started;
    }

    /**
     * Ends the resize of each of the cluster's instance groups and fleets that is RESIZING and asks for the instances
     * {@code sizes} gave it ({@link #sizes}), as its instances are now those: RUNNING with them, queuing the guide's
     * event of the resize done, and from then on the CoolDown of the automatic scaling rule that asked it, where it
     * still asks for that rule's count. One asked for others since resizes on until a resize of those ends. True where
     * one ended.
     */
    boolean resized(EmrCluster cluster, Map<String, List<Integer>> sizes, Instant at, String region) {
        boolean ended = false;
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            if (RESIZING.equals(group.getState()) && sizeOf(group).equals(sizes.get(group.getId()))) {
                Instant started = group.getResizeStartDateTime() != null ? group.getResizeStartDateTime() : at;
                groupIn(group, RUNNING);
                if (group.getRuleCoolDown() != null && group.getRuleResizeEndDateTime() == null
                        && Integer.valueOf(group.getRequestedInstanceCount()).equals(group.getRuleResizeCount())) {
                    group.setRuleResizeEndDateTime(at);
                }
                events.queue(events.instanceGroupResized(cluster, group, started, at), region);
                ended = true;
            }
        }
        for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
            if (RESIZING.equals(fleet.getState()) && sizeOf(fleet).equals(sizes.get(fleet.getId()))) {
                Instant started = fleet.getResizeStartDateTime() != null ? fleet.getResizeStartDateTime() : at;
                fleetIn(fleet, RUNNING);
                events.queue(events.instanceFleetResized(cluster, fleet, started, at), region);
                ended = true;
            }
        }
        return ended;
    }

    /**
     * Whether a resize of one of the cluster's instance groups or fleets is under way: RESIZING, or running and asking
     * for other instances than it has, as one asked just before a restart is until {@link #resizing} starts it.
     */
    static boolean resizes(EmrCluster cluster) {
        return cluster.getInstanceGroups().stream()
                .anyMatch(group -> RESIZING.equals(group.getState()) || resizeToStart(group))
                || cluster.getInstanceFleets().stream()
                .anyMatch(fleet -> RESIZING.equals(fleet.getState()) || resizeToStart(fleet));
    }

    private static boolean resizeToStart(EmrInstanceGroup group) {
        return RUNNING.equals(group.getState()) && group.getRequestedInstanceCount() != group.getRunningInstanceCount();
    }

    private static boolean resizeToStart(EmrInstanceFleet fleet) {
        return RUNNING.equals(fleet.getState())
                && (fleet.getTargetOnDemandCapacity() != fleet.getProvisionedOnDemandCapacity()
                || fleet.getTargetSpotCapacity() != fleet.getProvisionedSpotCapacity());
    }

    /** What each of the cluster's instance groups and fleets asks for, by id: a group's count, a fleet's targets. */
    static Map<String, List<Integer>> sizes(EmrCluster cluster) {
        Map<String, List<Integer>> sizes = new HashMap<>();
        cluster.getInstanceGroups().forEach(group -> sizes.put(group.getId(), sizeOf(group)));
        cluster.getInstanceFleets().forEach(fleet -> sizes.put(fleet.getId(), sizeOf(fleet)));
        return sizes;
    }

    private static List<Integer> sizeOf(EmrInstanceGroup group) {
        return List.of(group.getRequestedInstanceCount());
    }

    private static List<Integer> sizeOf(EmrInstanceFleet fleet) {
        return List.of(fleet.getTargetOnDemandCapacity(), fleet.getTargetSpotCapacity());
    }

    private static void releaseInstanceCapacity(EmrCluster cluster) {
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            group.setState(TERMINATED);
            // One that ended while it was provisioned ran none, and the instances it asked for, which ListInstances
            // listed, have ended, as an ended fleet's targets say what it ran.
            group.setTerminatedInstanceCount(group.getRunningInstanceCount() > 0 ? group.getRunningInstanceCount()
                    : group.getRequestedInstanceCount());
            group.setRunningInstanceCount(0);
        }
        for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
            fleet.setState(TERMINATED);
            fleet.setProvisionedOnDemandCapacity(0);
            fleet.setProvisionedSpotCapacity(0);
        }
    }

    /** Releases from 5.28.0 cancel RUNNING steps; a label not of the emr-x.y form is taken as current. */
    static boolean cancelsRunningSteps(String releaseLabel) {
        Matcher matcher = RELEASE_LABEL.matcher(releaseLabel == null ? "" : releaseLabel);
        if (!matcher.matches()) {
            return true;
        }
        int major = Integer.parseInt(matcher.group(1));
        int minor = Integer.parseInt(matcher.group(2));
        return major > 5 || (major == 5 && minor >= 28);
    }
}
