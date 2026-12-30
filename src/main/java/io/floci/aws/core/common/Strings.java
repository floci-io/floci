package io.floci.aws.core.common;

/** Readings of a string value that request parsing shares across services. */
public final class Strings {

    private Strings() {
    }

    /** The value, or null when it is null, empty or only white space: a blank member reads as a missing one. */
    public static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
