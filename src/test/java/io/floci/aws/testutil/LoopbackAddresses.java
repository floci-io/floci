package io.floci.aws.testutil;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;

/** Independent loopback addresses without requiring extra host interface aliases. */
public final class LoopbackAddresses {

    private LoopbackAddresses() {
    }

    /** Uses the second IPv4 loopback where available, otherwise the IPv6 loopback. */
    public static String secondary() {
        IOException unavailable = null;
        for (String address : new String[]{"127.0.0.2", "::1"}) {
            try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName(address))) {
                return address;
            } catch (IOException e) {
                if (unavailable == null) {
                    unavailable = e;
                } else {
                    unavailable.addSuppressed(e);
                }
            }
        }
        throw new UncheckedIOException("Tests require two independently bindable loopback addresses", unavailable);
    }
}
