package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UriPathsTest {

    @Test
    void dotSegmentsAreResolved() {
        assertEquals("/a/c", UriPaths.withoutDotSegments("/a/./b/../c"));
        assertEquals("/a/", UriPaths.withoutDotSegments("/a/b/.."));
        assertEquals("/a/", UriPaths.withoutDotSegments("/a/."));
        assertEquals("/a/b/", UriPaths.withoutDotSegments("/a/b/."));
        assertEquals("/a", UriPaths.withoutDotSegments("/./a"));
    }

    @Test
    void theRootIsNeverLeft() {
        assertEquals("/a", UriPaths.withoutDotSegments("/../a"));
        assertEquals("/b", UriPaths.withoutDotSegments("/../../b"));
        assertEquals("/", UriPaths.withoutDotSegments("/.."));
        assertEquals("/", UriPaths.withoutDotSegments("/"));
    }

    @Test
    void repeatedAndTrailingSlashesStay() {
        assertEquals("/a/b/", UriPaths.withoutDotSegments("/a/b/"));
        assertEquals("/a//b", UriPaths.withoutDotSegments("/a//b"));
        assertEquals("//a", UriPaths.withoutDotSegments("//a"));
        assertEquals("//a//b/", UriPaths.withoutDotSegments("//a//b/"));
        assertEquals("/a//c", UriPaths.withoutDotSegments("/a//b/../c"));
    }

    @Test
    void percentEncodedDotsStay() {
        assertEquals("/a/%2e%2e/b", UriPaths.withoutDotSegments("/a/%2e%2e/b"));
    }
}
