package io.floci.aws.services.dms.migration;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * The {@code CdcStopPosition} of a run: {@code server_time:} stops it once the replication instance's clock reaches
 * the time, and {@code commit_time:} stops it before the first transaction committed on the source after the time.
 * Both take a UTC timestamp such as {@code 2018-02-09T12:12:12}.
 */
record CdcStopPosition(boolean commitTime, Instant at) {

    private static final String SERVER_TIME = "server_time:";
    private static final String COMMIT_TIME = "commit_time:";

    /** The position {@code text} names, or {@code null} for no position. */
    static CdcStopPosition parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        boolean commit = text.startsWith(COMMIT_TIME);
        if (!commit && !text.startsWith(SERVER_TIME)) {
            throw invalid(text, null);
        }
        String time = text.substring((commit ? COMMIT_TIME : SERVER_TIME).length());
        try {
            return new CdcStopPosition(commit, LocalDateTime.parse(time).toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException e) {
            throw invalid(text, e);
        }
    }

    private static IllegalArgumentException invalid(String text, Exception cause) {
        return new IllegalArgumentException("CdcStopPosition " + text + " is not server_time:<timestamp> or"
                + " commit_time:<timestamp>, as in server_time:2018-02-09T12:12:12.", cause);
    }
}
