package io.floci.aws.core.common;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;

import javax.net.ssl.SSLSession;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the connection a request arrived on says of it, as IAM's global condition keys read it: {@code sourceIp}, the
 * address it was made from ({@link RequestSourceAddress}), {@code secure}, whether it was sent over TLS,
 * {@code headerKeys}, the value of each key the IAM user guide says the caller provides in an HTTP header it names
 * ({@link IamGlobalConditionKeys#headers}), for each header the client sent, {@code endpoint}, the VPC endpoint
 * the client's route sends it through ({@link RequestEndpoints#route}), or null for none, {@code signing}, how the
 * request was signed ({@link RequestSigning#of}), null for one signed in neither its header nor its query string, and
 * {@code tlsVersion}, the version of the TLS it was sent over, {@code 1.2} for TLS 1.2, null for none. With TLS on,
 * Floci's TLS proxy passes a TLS connection through to the HTTPS listener, which terminates it, so the request's own
 * connection says which it was.
 */
public record RequestConnection(String sourceIp, boolean secure, Map<String, String> headerKeys,
                                RequestEndpoint endpoint, RequestSigning signing, String tlsVersion) {

    /** A TLS protocol as JSSE names it, {@code TLSv1.2}, or {@code TLSv1} for TLS 1.0. */
    private static final Pattern TLS_PROTOCOL = Pattern.compile("TLSv(\\d+)(?:\\.(\\d+))?");

    /** A connection through no VPC endpoint. */
    public RequestConnection(String sourceIp, boolean secure, Map<String, String> headerKeys) {
        this(sourceIp, secure, headerKeys, null);
    }

    /** A connection for a request signed in neither its header nor its query string, over no TLS Floci reads. */
    public RequestConnection(String sourceIp, boolean secure, Map<String, String> headerKeys,
                             RequestEndpoint endpoint) {
        this(sourceIp, secure, headerKeys, endpoint, null, null);
    }

    /** This connection, the request made through {@code throughEndpoint}. */
    public RequestConnection through(RequestEndpoint throughEndpoint) {
        return new RequestConnection(sourceIp, secure, headerKeys, throughEndpoint, signing, tlsVersion);
    }

    /** The connection {@code request} arrived on. */
    public static RequestConnection of(HttpServerRequest request) {
        return new RequestConnection(RequestSourceAddress.of(request), request.isSSL(), headerKeys(request), null,
                RequestSigning.of(request, Instant.now()), request.isSSL() ? tlsVersion(request.sslSession()) : null);
    }

    /** The version of the TLS {@code session} speaks, {@code 1.2} for {@code TLSv1.2}, null for none. */
    static String tlsVersion(SSLSession session) {
        Matcher protocol = session == null || session.getProtocol() == null ? null
                : TLS_PROTOCOL.matcher(session.getProtocol());
        if (protocol == null || !protocol.matches()) {
            return null;
        }
        return protocol.group(1) + "." + (protocol.group(2) == null ? "0" : protocol.group(2));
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
