package io.floci.aws.services.ec2;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.InetAddress;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

// Its helper probes binds; these cases only compute.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class DocumentationRangesTest {

    @Test
    void aRangeHoldingAnAddressOfThisHostIsPassedOver() throws Exception {
        assertEquals(Optional.of("192.0.2.0/24"), DocumentationRanges.rangeHolding(List.of(address("10.253.125.135"))));
        // A namespace whose only address is 192.0.2.1.
        assertEquals(Optional.of("198.51.100.0/24"), DocumentationRanges.rangeHolding(List.of(address("192.0.2.1"))));
        assertEquals(Optional.of("203.0.113.0/24"), DocumentationRanges.rangeHolding(
                List.of(address("192.0.2.1"), address("198.51.100.200"))));
        assertEquals(Optional.empty(), DocumentationRanges.rangeHolding(
                List.of(address("192.0.2.1"), address("198.51.100.200"), address("203.0.113.9"))));
    }

    private static InetAddress address(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }
}
