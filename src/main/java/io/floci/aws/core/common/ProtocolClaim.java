package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;

/**
 * The result of claiming an inbound request's wire protocol from its
 * non-payload signals.
 *
 * @param protocol  the claimed wire protocol
 * @param service   the resolved service descriptor, or null when the claim
 *                  signals identify a protocol but not a known service
 * @param operation the operation name from the rpcv2 path or the X-Amz-Target
 *                  suffix, or null when not derivable from the claim signals
 * @param target    the raw X-Amz-Target header value, or null when absent
 */
public record ProtocolClaim(WireProtocol protocol, ServiceDescriptor service, String operation, String target) {

    static ProtocolClaim rest() {
        return new ProtocolClaim(WireProtocol.REST, null, null, null);
    }

    /** The service claimed for {@code ctx}, or null when no claim names one. */
    static ServiceDescriptor serviceOf(ContainerRequestContext ctx) {
        return ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                ? claim.service() : null;
    }
}
