package io.floci.aws.services.ec2.net;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** How Floci reads a run of {@link VpcRoutes#script}: the routes it set, and what it reports of the others. */
class VpcRoutesTest {

    /** As a run reports it, stdout and stderr together, in any order. */
    private static final String OUTPUT = """
            left out the route to 192.0.2.0/24: it covers an address the namespace reaches Floci at
              set the route to 10.100.0.0/16
            kept the route to 10.101.0.0/16 that is not Floci's

            set the route to 192.0.2.7/32
            could not delete 10.90.0.0/16
            """;

    @Test
    void theRoutesSetAreThoseTheRunReportsItSet() {
        VpcRoutes.Entry set = new VpcRoutes.Entry("10.100.0.0/16", "10.0.1.5", "i-1");
        VpcRoutes.Entry blackhole = new VpcRoutes.Entry("192.0.2.7/32", null, "i-stopped");
        VpcRoutes.Entry leftOut = new VpcRoutes.Entry("192.0.2.0/24", "10.0.1.5", "i-1");
        VpcRoutes.Entry kept = new VpcRoutes.Entry("10.101.0.0/16", "10.0.1.5", "i-1");
        VpcRoutes.Entry invalid = new VpcRoutes.Entry("not-a-cidr", "10.0.1.5", "i-1");
        List<VpcRoutes.Entry> due = List.of(set, blackhole, leftOut, kept, invalid);

        assertEquals(List.of(set, blackhole), VpcRoutes.setBy(due, OUTPUT));
        // Output that couldn't be read reports none set.
        assertEquals(List.of(), VpcRoutes.setBy(due, "(output unavailable: docker is down)"));
        assertEquals(List.of(), VpcRoutes.setBy(due, null));
    }

    @Test
    void whatIsLoggedIsTheReportsOfTheRoutesLeftAsIs() {
        assertEquals("""
                left out the route to 192.0.2.0/24: it covers an address the namespace reaches Floci at
                kept the route to 10.101.0.0/16 that is not Floci's

                could not delete 10.90.0.0/16""", VpcRoutes.unsetReports(OUTPUT));
        assertEquals("", VpcRoutes.unsetReports("set the route to 10.100.0.0/16\n"));
        assertEquals("", VpcRoutes.unsetReports(null));
    }
}
