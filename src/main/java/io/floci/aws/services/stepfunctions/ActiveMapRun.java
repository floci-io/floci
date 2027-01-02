package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.model.MapRun;

/** A Map run in progress. Its counts live in {@code progress}, and its record is taken from there when asked for. */
record ActiveMapRun(String mapRunArn, String executionArn, double startDate, MapProgress progress, int redriveCount,
                    Double redriveDate) {

    static final String RUNNING = "RUNNING";
    static final String SUCCEEDED = "SUCCEEDED";
    static final String FAILED = "FAILED";
    static final String ABORTED = "ABORTED";

    /** A run that starts for the first time. */
    ActiveMapRun(String mapRunArn, String executionArn, double startDate, MapProgress progress) {
        this(mapRunArn, executionArn, startDate, progress, 0, null);
    }

    MapRun running() {
        return describe(RUNNING);
    }

    /** The record of the run once it has ended as {@code status}, now. */
    MapRun ended(String status) {
        MapRun run = describe(RUNNING);
        run.end(status);
        return run;
    }

    private MapRun describe(String status) {
        MapRun run = new MapRun();
        run.setMapRunArn(mapRunArn);
        run.setExecutionArn(executionArn);
        run.setStartDate(startDate);
        run.setStatus(status);
        run.setRedriveCount(redriveCount);
        run.setRedriveDate(redriveDate);
        progress.describe(run);
        return run;
    }
}
