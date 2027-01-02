package io.floci.aws.testing;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** IPv6 CIDR arithmetic for EC2 tests that need a subnet range inside a VPC's allocated block. */
public final class Ec2Ipv6Fixtures {

    private Ec2Ipv6Fixtures() {
    }

    /**
     * The first four groups of subnet 1 within the VPC's allocated /56 ({@code vpcCidr} is the
     * {@code ipv6CidrBlock} CreateVpc returned), with a nonzero fourth group. Append {@code ::/64}
     * for the canonical subnet CIDR.
     */
    public static String subnetPrefix(String vpcCidr) throws UnknownHostException {
        return subnetPrefix(vpcCidr, 1);
    }

    /** As {@link #subnetPrefix(String)}, for the subnet of that {@code index} (0 to 255) within the /56. */
    public static String subnetPrefix(String vpcCidr, int index) throws UnknownHostException {
        byte[] address = InetAddress.ofLiteral(vpcCidr.split("/")[0]).getAddress();
        address[7] = (byte) index;
        return String.join(":", Arrays.copyOf(InetAddress.getByAddress(address).getHostAddress().split(":"), 4));
    }
}
