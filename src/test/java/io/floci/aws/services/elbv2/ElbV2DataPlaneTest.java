package io.floci.aws.services.elbv2;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ElbV2DataPlaneTest {

    @Test
    void redirectPathPlaceholderOmitsLeadingSlash() {
        assertEquals("/workflows",
                ElbV2DataPlane.substitute("/#{path}", "example.org", "443", "/workflows", "HTTP", ""));
        assertEquals("/new/workflows",
                ElbV2DataPlane.substitute("/new/#{path}", "example.org", "443", "/workflows", "HTTP", ""));
        assertEquals("workflows",
                ElbV2DataPlane.substitute("#{path}", "example.org", "443", "/workflows", "HTTP", ""));
    }

    @Test
    void redirectPathPlaceholderIsEmptyForRootPath() {
        assertEquals("/",
                ElbV2DataPlane.substitute("/#{path}", "example.org", "443", "/", "HTTP", ""));
    }
}
