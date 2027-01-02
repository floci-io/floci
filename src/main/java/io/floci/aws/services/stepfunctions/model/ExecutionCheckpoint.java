package io.floci.aws.services.stepfunctions.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * How far one line of states has come: an execution's own, a Parallel branch's or a Map iteration's. A redrive goes on
 * from here. The state it is at holds the lines it fanned out to, so an execution's checkpoint is a tree.
 *
 * <p>The worker running the line is its only writer. Each step replaces {@link Position} as a whole, so a reader on
 * another thread sees one step or the next. The nodes it holds are never changed.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ExecutionCheckpoint {

    /** Null until the line starts. */
    private volatile Position position;
    /** What a Distributed Map keeps of the child execution this line is, null for any other line. */
    private volatile ChildRun childRun;

    /**
     * @param state the state the line is at, or null once it has run its last one
     * @param input the state's input, or the line's output once it has run its last state
     * @param variables the workflow variables the state started with
     * @param enteredEventId the state's Entered event, or null for a state not entered yet
     * @param fanOut the lines the state started, or null when it started none
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Position(String state, JsonNode input, JsonNode variables, Long enteredEventId, FanOut fanOut) {

        @JsonIgnore
        public boolean isEntered() {
            return enteredEventId != null;
        }
    }

    /**
     * The branches of a Parallel or the iterations of a Map.
     *
     * @param lines the branches or iterations by index
     * @param dataset what a Map iterates over, null for a Parallel
     * @param mapRun the Map run of a Distributed Map, null for any other state
     * @param result the state's result once every line has ended, before the state's output is made of it
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FanOut(ConcurrentSkipListMap<Integer, ExecutionCheckpoint> lines, Dataset dataset,
                         StartedMapRun mapRun, JsonNode result) {

        public static FanOut ofBranches() {
            return new FanOut(new ConcurrentSkipListMap<>(), null, null, null);
        }

        public static FanOut ofItems(Dataset dataset, StartedMapRun mapRun) {
            return new FanOut(new ConcurrentSkipListMap<>(), dataset, mapRun, null);
        }

        public ExecutionCheckpoint line(int index) {
            return lines.computeIfAbsent(index, none -> new ExecutionCheckpoint());
        }

        public FanOut withMapRun(StartedMapRun run) {
            return new FanOut(lines, dataset, run, result);
        }

        public FanOut withResult(JsonNode ended) {
            return new FanOut(lines, dataset, mapRun, ended);
        }

        private FanOut frozen() {
            ConcurrentSkipListMap<Integer, ExecutionCheckpoint> copies = new ConcurrentSkipListMap<>();
            for (Map.Entry<Integer, ExecutionCheckpoint> line : lines.entrySet()) {
                copies.put(line.getKey(), line.getValue().frozen());
            }
            return new FanOut(copies, dataset, mapRun, result);
        }
    }

    /**
     * @param source where the items came from, which decides what {@code $$.Map.Item} holds
     * @param batches the items as an ItemBatcher grouped them, or null without one
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Dataset(JsonNode items, String source, JsonNode batches) {
    }

    @RegisterForReflection
    public record StartedMapRun(String label, String id, String arn, double startDate, int redriveCount) {

        public StartedMapRun redriven() {
            return new StartedMapRun(label, id, arn, startDate, redriveCount + 1);
        }
    }

    /**
     * @param input the child's input
     * @param startedAt when the child first started, in epoch milliseconds
     * @param endedAt when it last ended, 0 while it has not
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChildRun(JsonNode input, long startedAt, long endedAt, int redriveCount) {

        public ChildRun ended(long now) {
            return new ChildRun(input, startedAt, now, redriveCount);
        }

        public ChildRun redriven() {
            return new ChildRun(input, startedAt, 0L, redriveCount + 1);
        }
    }

    public Position getPosition() { return position; }
    public void setPosition(Position position) { this.position = position; }

    public ChildRun getChildRun() { return childRun; }
    public void setChildRun(ChildRun childRun) { this.childRun = childRun; }

    @JsonIgnore
    public boolean isStarted() {
        return position != null;
    }

    /** Whether the line ran its last state, whose output {@link Position#input} then is. */
    @JsonIgnore
    public boolean isFinished() {
        Position current = position;
        return current != null && current.state() == null;
    }

    @JsonIgnore
    public FanOut getFanOut() {
        Position current = position;
        return current == null ? null : current.fanOut();
    }

    /** Has the line at {@code state}, or at its end when that is null, and entering nothing yet. */
    public void moveTo(String state, JsonNode input, JsonNode variables) {
        position = new Position(state, input, variables, null, null);
    }

    public void entered(long eventId) {
        Position current = position;
        if (current != null) {
            position = new Position(current.state(), current.input(), current.variables(), eventId, null);
        }
    }

    /** Keeps {@code fanOut} as what the current state started, or forgets it when null. */
    public void fanOut(FanOut fanOut) {
        Position current = position;
        if (current != null) {
            position = new Position(current.state(), current.input(), current.variables(), current.enteredEventId(),
                    fanOut);
        }
    }

    /** Has the line start over. */
    public void restart() {
        position = null;
    }

    /** A copy that later steps leave alone. */
    public ExecutionCheckpoint frozen() {
        ExecutionCheckpoint copy = new ExecutionCheckpoint();
        Position current = position;
        if (current != null) {
            copy.position = new Position(current.state(), current.input(), current.variables(),
                    current.enteredEventId(), current.fanOut() == null ? null : current.fanOut().frozen());
        }
        copy.childRun = childRun;
        return copy;
    }
}
