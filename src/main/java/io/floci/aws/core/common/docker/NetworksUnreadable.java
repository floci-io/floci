package io.floci.aws.core.common.docker;

import java.util.List;

/**
 * Floci's Docker networks could not be read, so a listener's addresses on them could not be given. {@link #addresses}
 * are the ones that could, which do not depend on Docker.
 */
public final class NetworksUnreadable extends IllegalStateException {

    private final transient List<String> addresses;

    public NetworksUnreadable(List<String> addresses, IllegalStateException cause) {
        super(cause.getMessage(), cause);
        this.addresses = List.copyOf(addresses);
    }

    public List<String> addresses() {
        return addresses;
    }
}
