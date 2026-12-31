package io.floci.aws.services.datasync.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The file and byte counters of a task execution, each set by the phase that establishes it. */
@RegisterForReflection
public record DataSyncTransferCounters(long estimatedFilesToTransfer, long estimatedBytesToTransfer,
                                       long estimatedFilesToDelete, long filesPrepared, long filesTransferred,
                                       long bytesTransferred, long filesSkipped, long filesDeleted,
                                       long filesVerified) {

    public static final DataSyncTransferCounters NONE = new DataSyncTransferCounters(0, 0, 0, 0, 0, 0, 0, 0, 0);

    public DataSyncTransferCounters prepared(long files, long bytes, long deletes, long prepared) {
        return new DataSyncTransferCounters(files, bytes, deletes, prepared, filesTransferred, bytesTransferred,
                filesSkipped, filesDeleted, filesVerified);
    }

    public DataSyncTransferCounters transferred(long files, long bytes, long skipped, long deleted) {
        return new DataSyncTransferCounters(estimatedFilesToTransfer, estimatedBytesToTransfer,
                estimatedFilesToDelete, filesPrepared, files, bytes, skipped, deleted, filesVerified);
    }

    public DataSyncTransferCounters verified(long files) {
        return new DataSyncTransferCounters(estimatedFilesToTransfer, estimatedBytesToTransfer,
                estimatedFilesToDelete, filesPrepared, filesTransferred, bytesTransferred, filesSkipped,
                filesDeleted, files);
    }
}
