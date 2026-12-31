package io.floci.aws.core.common.docker;

import java.util.List;

/**
 * Where {@link ContainerLogStreamer} sends container log lines: a store of named log groups, each holding
 * named log streams of timestamped events, kept per account and region. The emulator that owns the
 * store provides the one implementation.
 *
 * <p>A null {@code accountId} means the account of the current request.
 */
public interface ContainerLogSink {

    /**
     * One log line as the streamer read it.
     *
     * @param timestamp when the streamer read the line, in milliseconds since the epoch
     * @param message the line, without its line ending
     */
    record Event(long timestamp, String message) {
    }

    /**
     * Creates the log group if it does not exist yet. Returns normally when it already exists, or when the
     * store refuses the request as an error of its own; throws for any other failure.
     */
    default void ensureGroup(String accountId, String logGroup, String region) {
        ensureGroup(accountId, logGroup, null, region);
    }

    /**
     * As above, the group being encrypted with the KMS key {@code kmsKeyArn} names from then on, also when it exists
     * already. When null, a new group is encrypted with the store's own key, and an existing one keeps its key.
     */
    void ensureGroup(String accountId, String logGroup, String kmsKeyArn, String region);

    /**
     * Creates the log stream in the log group if it does not exist yet. Returns normally when it already
     * exists, or when the store refuses the request as an error of its own; throws for any other failure.
     */
    void ensureStream(String accountId, String logGroup, String logStream, String region);

    /**
     * Appends the events, in order, to the log stream.
     */
    void putEvents(String accountId, String logGroup, String logStream, List<Event> events, String region);
}
