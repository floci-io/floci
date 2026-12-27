package io.floci.aws.services.amplify.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Set;

/**
 * A job of a branch, which for a manually deployed app is one deployment.
 *
 * @param number     the job's id, which its ARN, its files and the branch's {@code activeJobId} pad to ten digits
 * @param reservedAt when the job was made, in epoch seconds
 * @param started    whether its deployment was started, which a job {@code CreateDeployment} made waits for
 * @param files      the files of its {@code fileMap}, or null when it is deployed from a zip or a source URL
 * @param filesId    names the folder of its files, since a branch made again numbers its jobs from 1 again
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record Job(String accountId, String region, String appId, String branchName, int number, String jobArn,
                  String status, double reservedAt, boolean started, Double startTime, Double endTime,
                  String sourceUrl, String sourceUrlType, List<String> files, String filesId, List<Step> steps) {

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCEED = "SUCCEED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    private static final Set<String> TERMINAL = Set.of(SUCCEED, FAILED, CANCELLED);

    /** One step of a job. {@code hasFiles} says whether its log and artifact were stored. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Step(String stepName, String status, Double startTime, Double endTime, String statusReason,
                       boolean hasFiles) {
    }

    @JsonIgnore
    public boolean isTerminal() {
        return TERMINAL.contains(status);
    }

    @JsonIgnore
    public String paddedNumber() {
        return padded(number);
    }

    public static String padded(int number) {
        return String.format("%010d", number);
    }

    public Job asStarted() {
        return new Job(accountId, region, appId, branchName, number, jobArn, status, reservedAt, true, startTime,
                endTime, sourceUrl, sourceUrlType, files, filesId, steps);
    }

    public Job with(String newStatus, Double newStart, Double newEnd, List<Step> newSteps) {
        return new Job(accountId, region, appId, branchName, number, jobArn, newStatus, reservedAt, started, newStart,
                newEnd, sourceUrl, sourceUrlType, files, filesId, newSteps);
    }
}
