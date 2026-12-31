package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

/** AWS JSON requires the protocol's Content-Type even when the operation has no output. */
@Provider
public class AwsJsonContentTypeFilter implements ContainerResponseFilter {

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (response.getStatus() != 200 || response.hasEntity() || response.getMediaType() != null) {
            return;
        }
        if (!(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)) {
            return;
        }

        String contentType = switch (claim.protocol()) {
            case AWS_JSON_1_0 -> AwsJsonController.CONTENT_TYPE_AWS_JSON_1_0;
            case AWS_JSON_1_1 -> AwsJson11Controller.CONTENT_TYPE_AWS_JSON_1_1;
            default -> null;
        };
        if (contentType != null) {
            response.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, contentType);
        }
    }
}
