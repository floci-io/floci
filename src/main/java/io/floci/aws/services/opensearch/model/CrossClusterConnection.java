package io.floci.aws.services.opensearch.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Set;

/**
 * A cross-cluster connection from its local domain, which sees it as outbound, to its remote one, which sees it as
 * inbound.
 *
 * @param inbound null when the connection failed its validation: its remote side never gets one
 */
@RegisterForReflection
public record CrossClusterConnection(String id, String alias, String mode, String skipUnavailable, String endpoint,
                                     Peer local, Peer remote, Side outbound, Side inbound) {

    public static final String VALIDATION_FAILED = "VALIDATION_FAILED";
    public static final String PENDING_ACCEPTANCE = "PENDING_ACCEPTANCE";
    public static final String ACTIVE = "ACTIVE";
    public static final String REJECTED = "REJECTED";
    public static final String DELETED = "DELETED";
    private static final Set<String> LIVE = Set.of(PENDING_ACCEPTANCE, ACTIVE);

    /** One of the two domains. */
    @RegisterForReflection
    public record Peer(String ownerId, String domainName, String region) {
    }

    /**
     * What one of the two domains sees.
     *
     * @param deletedAt when the side was deleted, in epoch seconds, null while it is not
     */
    @RegisterForReflection
    public record Side(String status, String message, Long deletedAt) {
        public Side(String status, String message) {
            this(status, message, null);
        }
    }

    public CrossClusterConnection with(Side newOutbound, Side newInbound) {
        return new CrossClusterConnection(id, alias, mode, skipUnavailable, endpoint, local, remote, newOutbound,
                newInbound);
    }

    /** Whether the connection is waiting for its acceptance or in use. */
    public boolean live() {
        return LIVE.contains(outbound.status());
    }
}
