package io.floci.aws.services.iot;

import java.time.Instant;
import java.util.Locale;

/** Sort keys for IoT listings and their page tokens. */
final class IotSortKeys {

    private IotSortKeys() {
    }

    /** A key whose ascending order is by time, oldest or newest first, then id. */
    static String byTime(Instant time, String id, boolean oldestFirst) {
        long seconds = oldestFirst ? time.getEpochSecond() : Long.MAX_VALUE - time.getEpochSecond();
        int nanos = oldestFirst ? time.getNano() : 999_999_999 - time.getNano();
        return String.format(Locale.ROOT, "%019d.%09d/%s", seconds, nanos, id);
    }
}
