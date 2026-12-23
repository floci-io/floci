package io.floci.aws.core.common;

import java.time.Instant;

/** Converts between Instants or epoch milliseconds and the millisecond-precision epoch seconds of AWS JSON timestamps. */
public final class EpochSeconds {

    private EpochSeconds() {
    }

    public static double fromInstant(Instant instant) {
        return fromMillis(instant.toEpochMilli());
    }

    public static double fromMillis(long epochMillis) {
        return epochMillis / 1000.0;
    }

    /** Epoch milliseconds for a (possibly fractional) epoch-seconds value, rounded to the nearest millisecond. */
    public static long toMillis(double epochSeconds) {
        return Math.round(epochSeconds * 1000.0);
    }
}
