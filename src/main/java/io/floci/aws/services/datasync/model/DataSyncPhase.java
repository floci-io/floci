package io.floci.aws.services.datasync.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** What one phase of a task execution came to, and how long it took once it ran. */
@RegisterForReflection
public record DataSyncPhase(String status, Long durationMillis) {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SUCCESS = DataSyncTaskExecution.STATUS_SUCCESS;
    public static final String STATUS_ERROR = DataSyncTaskExecution.STATUS_ERROR;

    public static final DataSyncPhase PENDING = new DataSyncPhase(STATUS_PENDING, null);
}
