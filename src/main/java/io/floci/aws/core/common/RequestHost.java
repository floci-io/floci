package io.floci.aws.core.common;

import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import jakarta.ws.rs.container.ContainerRequestContext;

import java.net.URI;

/**
 * The host a client addressed. HTTP/2 (RFC 9113 section 8.3.1) sends {@code :authority} and no
 * {@code Host} header, and curl and browsers use HTTP/2 over HTTPS.
 */
public final class RequestHost {

    private RequestHost() {
    }

    public static String of(ContainerRequestContext requestContext) {
        String hostHeader = requestContext.getHeaderString("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            return hostHeader.trim();
        }
        return of(hostHeader, requestContext.getUriInfo().getRequestUri());
    }

    /**
     * The {@code Host} header when present, else the request URI authority, which the container
     * builds from {@code :authority} on HTTP/2.
     */
    public static String of(String hostHeader, URI requestUri) {
        if (hostHeader != null && !hostHeader.isBlank()) {
            return hostHeader.trim();
        }
        return requestUri != null ? requestUri.getAuthority() : null;
    }

    public static String of(HttpServerRequest request) {
        String hostHeader = request.getHeader("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            return hostHeader.trim();
        }
        HostAndPort authority = request.authority();
        return authority != null ? authority.toString() : null;
    }

    /** {@code host} without a {@code :<digits>} at its end, and unchanged when it has none or nothing before it. */
    public static String withoutPort(String host) {
        int colon = host.lastIndexOf(':');
        if (colon <= 0 || colon == host.length() - 1) {
            return host;
        }
        for (int i = colon + 1; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c < '0' || c > '9') {
                return host;
            }
        }
        return host.substring(0, colon);
    }
}
