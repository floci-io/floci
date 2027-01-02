package io.floci.aws.services.stepfunctions.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.EpochSeconds;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Execution {
    private String executionArn;
    private String stateMachineArn;
    private String stateMachineVersionArn;
    private String stateMachineAliasArn;
    private StateMachine startedConfiguration;
    private String name;
    private String status = "RUNNING"; // RUNNING, SUCCEEDED, FAILED, TIMED_OUT, ABORTED
    private String input;
    private String output;
    private double startDate;
    private Double stopDate;
    private String error;
    private String cause;
    private List<HistoryEvent> history = new ArrayList<>();
    private int redriveCount;
    private Double redriveDate;
    /** Where a redrive goes on from. Null for an execution that keeps none, which cannot be redriven. */
    private ExecutionCheckpoint checkpoint;
    /** The redriveDate each recent clientToken was answered with, oldest first. */
    private Map<String, Double> redriveTokens = new LinkedHashMap<>();
    private String mockedTestCase;
    /** How many mocked responses each state has used. */
    private Map<String, Integer> mockedResponses = new ConcurrentHashMap<>();
    @JsonIgnore
    private transient Set<ExecutionStatusSubscription> statusSubscriptions;

    public Execution() {
        this.startDate = EpochSeconds.fromMillis(System.currentTimeMillis());
    }

    public String getExecutionArn() { return executionArn; }
    public void setExecutionArn(String executionArn) { this.executionArn = executionArn; }

    public String getStateMachineArn() { return stateMachineArn; }
    public void setStateMachineArn(String stateMachineArn) { this.stateMachineArn = stateMachineArn; }

    public String getStateMachineVersionArn() { return stateMachineVersionArn; }
    public void setStateMachineVersionArn(String stateMachineVersionArn) {
        this.stateMachineVersionArn = stateMachineVersionArn;
    }

    public String getStateMachineAliasArn() { return stateMachineAliasArn; }
    public void setStateMachineAliasArn(String stateMachineAliasArn) {
        this.stateMachineAliasArn = stateMachineAliasArn;
    }

    /** The state machine's definition, role and settings as they were when this execution started. */
    public StateMachine getStartedConfiguration() { return startedConfiguration; }
    public void setStartedConfiguration(StateMachine startedConfiguration) {
        this.startedConfiguration = startedConfiguration;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getStatus() { return status; }
    public synchronized void setStatus(String status) {
        this.status = status;
        if (!"RUNNING".equals(status) && statusSubscriptions != null) {
            Set<ExecutionStatusSubscription> subscriptions = statusSubscriptions;
            statusSubscriptions = null;
            for (ExecutionStatusSubscription subscription : subscriptions) {
                subscription.signal();
            }
        }
    }

    synchronized void registerStatusSubscription(ExecutionStatusSubscription subscription) {
        if (!"RUNNING".equals(status)) {
            subscription.signal();
            return;
        }
        if (statusSubscriptions == null) {
            statusSubscriptions = new HashSet<>();
        }
        statusSubscriptions.add(subscription);
    }

    synchronized void unregisterStatusSubscription(ExecutionStatusSubscription subscription) {
        if (statusSubscriptions != null) {
            statusSubscriptions.remove(subscription);
            if (statusSubscriptions.isEmpty()) {
                statusSubscriptions = null;
            }
        }
    }

    public String getInput() { return input; }
    public void setInput(String input) { this.input = input; }

    public String getOutput() { return output; }
    public void setOutput(String output) { this.output = output; }

    public double getStartDate() { return startDate; }
    public void setStartDate(double startDate) { this.startDate = startDate; }

    public Double getStopDate() { return stopDate; }
    public void setStopDate(Double stopDate) { this.stopDate = stopDate; }

    public String getError() { return error; }
    public void setError(String error) { this.error = error; }

    public String getCause() { return cause; }
    public void setCause(String cause) { this.cause = cause; }

    public List<HistoryEvent> getHistory() { return history; }
    public void setHistory(List<HistoryEvent> history) {
        this.history = history != null ? history : new ArrayList<>();
    }

    /** How many times this execution has been redriven. */
    public int getRedriveCount() { return redriveCount; }
    public void setRedriveCount(int redriveCount) { this.redriveCount = redriveCount; }

    /** When this execution was last redriven, null when it never was. */
    public Double getRedriveDate() { return redriveDate; }
    public void setRedriveDate(Double redriveDate) { this.redriveDate = redriveDate; }

    public ExecutionCheckpoint getCheckpoint() { return checkpoint; }
    public void setCheckpoint(ExecutionCheckpoint checkpoint) { this.checkpoint = checkpoint; }

    public Map<String, Double> getRedriveTokens() { return redriveTokens; }
    public void setRedriveTokens(Map<String, Double> redriveTokens) {
        this.redriveTokens = redriveTokens != null ? new LinkedHashMap<>(redriveTokens) : new LinkedHashMap<>();
    }

    /** The mock test case this execution runs under, null for none. */
    public String getMockedTestCase() { return mockedTestCase; }
    public void setMockedTestCase(String mockedTestCase) { this.mockedTestCase = mockedTestCase; }

    public Map<String, Integer> getMockedResponses() { return mockedResponses; }
    public void setMockedResponses(Map<String, Integer> mockedResponses) {
        this.mockedResponses = mockedResponses != null
                ? new ConcurrentHashMap<>(mockedResponses) : new ConcurrentHashMap<>();
    }

    /**
     * This execution running again, redriven at {@code redriveDate}: another object, so the worker of the attempt that
     * ended keeps one that stays ended. The caller gives it its history.
     */
    public Execution redriven(double redriveDate) {
        Execution next = new Execution();
        next.executionArn = executionArn;
        next.stateMachineArn = stateMachineArn;
        next.stateMachineVersionArn = stateMachineVersionArn;
        next.stateMachineAliasArn = stateMachineAliasArn;
        next.startedConfiguration = startedConfiguration;
        next.name = name;
        next.input = input;
        next.startDate = startDate;
        next.redriveCount = redriveCount + 1;
        next.redriveDate = redriveDate;
        next.checkpoint = checkpoint.frozen();
        next.setRedriveTokens(redriveTokens);
        next.mockedTestCase = mockedTestCase;
        next.setMockedResponses(mockedResponses);
        return next;
    }
}
