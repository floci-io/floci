package io.floci.aws.core.common;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the connection a request arrived on says of it, as IAM's global condition keys read it: {@code sourceIp}, the
 * address it was made from ({@link RequestSourceAddress}), {@code secure}, whether it was sent over TLS,
 * {@code headerKeys}, the value of each key the IAM user guide says the caller provides in an HTTP header it names
 * ({@link IamGlobalConditionKeys#headers}), for each header the client sent, and {@code endpoint}, the VPC endpoint
 * the client's route sends it through ({@link RequestEndpoints#route}), or null for none. With TLS on, Floci's TLS
 * proxy passes a TLS connection through to the HTTPS listener, which terminates it, so the request's own connection
 * says which it was.
 */
public record RequestConnection(String sourceIp, boolean secure, Map<String, String> headerKeys,
                                RequestEndpoint endpoint) {

    /** A connection through no VPC endpoint. */
    public RequestConnection(String sourceIp, boolean secure, Map<String, String> headerKeys) {
        this(sourceIp, secure, headerKeys, null);
    }

    /** This connection, the request made through {@code throughEndpoint}. */
    public RequestConnection through(RequestEndpoint throughEndpoint) {
        return new RequestConnection(sourceIp, secure, headerKeys, throughEndpoint);
    }

    /** The connection {@code request} arrived on. */
    public static RequestConnection of(HttpServerRequest request) {
        return new RequestConnection(RequestSourceAddress.of(request), request.isSSL(), headerKeys(request));
    }

    /**
     * The value of each key the IAM user guide says the caller provides in an HTTP header ({@link
     * IamGlobalConditionKeys#headers}), for each of those headers {@code request} carries.
     */
    public static Map<String, String> headerKeys(HttpServerRequest request) {
        Map<String, String> headerKeys = new LinkedHashMap<>();
        IamGlobalConditionKeys.headers().forEach((key, header) -> {
            String value = request.getHeader(header);
            if (value != null && !value.isBlank()) {
                headerKeys.put(key, value);
            }
        });
        return Map.copyOf(headerKeys);
    }

    /**
     * The connection of the request {@code current} holds, or null off a request: on a background thread the
     * request-scoped bean has no context to read.
     */
    public static RequestConnection ofCurrent(CurrentVertxRequest current) {
        ArcContainer container = Arc.container();
        if (current == null || container != null
                && (!container.isRunning() || !container.requestContext().isActive())) {
            return null;
        }
        RoutingContext context = current.getCurrent();
        return context == null || context.request() == null ? null : of(context.request());
    }
}
