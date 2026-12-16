package io.floci.aws.testing;

/** Regular expressions shared by tests. */
public final class TestPatterns {

    public static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    public static final String UUID_V4_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    public static final String XRAY_TRACE_ID_PATTERN = "1-[0-9a-f]{8}-[0-9a-f]{24}";

    private TestPatterns() {
    }
}
