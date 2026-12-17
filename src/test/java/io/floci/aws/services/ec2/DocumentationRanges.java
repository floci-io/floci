package io.floci.aws.services.ec2;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.SocketException;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The RFC 5737 documentation ranges (TEST-NET-1 to 3), chosen at run time so that a harness that gives this host one
 * of them (a namespace whose only address is 192.0.2.1) does not turn a test's "nowhere" into the host's own address.
 */
final class DocumentationRanges {

    private static final List<String> TEST_NETS = List.of("192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24");

    private DocumentationRanges() {
    }

    /**
     * A documentation range that holds none of this host's IPv4 addresses, on any interface: a source this host
     * connects from is never in it. Skips the test when every range holds one.
     */
    static String rangeHoldingNoLocalAddress() throws SocketException {
        Optional<String> range = rangeHolding(NetworkInterface.networkInterfaces()
                .flatMap(NetworkInterface::inetAddresses).filter(Inet4Address.class::isInstance).toList());
        assumeTrue(range.isPresent(), "every TEST-NET range holds an address of this host");
        return range.get();
    }

    /** The first documentation range that holds none of {@code local}. */
    static Optional<String> rangeHolding(List<InetAddress> local) {
        return TEST_NETS.stream().filter(cidr -> local.stream().noneMatch(address -> contains(cidr, address)))
                .findFirst();
    }

    /**
     * An address of a documentation range that holds no address of this host and that this host cannot bind, as it
     * proves by trying. Skips the test when there is none.
     */
    static String unbindableAddress() throws SocketException {
        String range = rangeHoldingNoLocalAddress();
        String address = range.substring(0, range.lastIndexOf('.')) + ".1";
        assumeTrue(!bindable(address), "this host can bind " + address + " although it holds no such address");
        return address;
    }

    static boolean contains(String cidr, InetAddress address) {
        byte[] network;
        try {
            network = InetAddress.getByName(cidr.substring(0, cidr.indexOf('/'))).getAddress();
        } catch (IOException e) {
            throw new IllegalArgumentException(cidr, e);
        }
        int prefix = Integer.parseInt(cidr.substring(cidr.indexOf('/') + 1));
        byte[] host = address.getAddress();
        for (int bit = 0; bit < prefix; bit++) {
            int mask = 0x80 >>> (bit % 8);
            if ((host[bit / 8] & mask) != (network[bit / 8] & mask)) {
                return false;
            }
        }
        return true;
    }

    private static boolean bindable(String address) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(InetAddress.getByName(address), 0));
            return true;
        } catch (IOException refused) {
            return false;
        }
    }
}
