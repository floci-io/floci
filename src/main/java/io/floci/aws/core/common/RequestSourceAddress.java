package io.floci.aws.core.common;

import io.floci.aws.config.ProxyPeerAddresses;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InstanceHandle;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;

/**
 * The address a request was made from, as CloudTrail's {@code sourceIPAddress} names it: the remote address of the
 * connection the request arrived on. With TLS on, a request reaches Quarkus through Floci's own TLS proxy, whose
 * connection comes from loopback; the address is then that of the client the proxy accepted, as
 * {@link ProxyPeerAddresses} records it. An {@code X-Forwarded-For} header is not read on its own, since any client
 * can send one. Behind a proxy that Quarkus's own proxy settings trust, Quarkus gives the request the address that
 * proxy forwards as its remote address; the client Floci's TLS proxy accepted still comes first.
 */
public final class RequestSourceAddress {

    private RequestSourceAddress() {
    }

    /**
     * The address of the request {@code current} holds, or null off a request ({@link RequestConnection#ofCurrent}).
     */
    public static String ofCurrent(CurrentVertxRequest current) {
        RequestConnection connection = RequestConnection.ofCurrent(current);
        return connection == null ? null : connection.sourceIp();
    }

    /** The request's remote host, or null when the connection names none. */
    public static String of(HttpServerRequest request) {
        return of(request, proxyPeerAddresses());
    }

    /** As above, with {@code peers} the registry of the clients Floci's TLS proxy carries, or null for none. */
    public static String of(HttpServerRequest request, ProxyPeerAddresses peers) {
        SocketAddress client = socketAddressOf(request, peers);
        return client == null ? null : client.host();
    }

    /**
     * The socket address the request was made from, its port included: the client Floci's TLS proxy accepted, or
     * the request's remote address. Null when the connection names none.
     */
    public static SocketAddress socketAddressOf(HttpServerRequest request) {
        return socketAddressOf(request, proxyPeerAddresses());
    }

    private static SocketAddress socketAddressOf(HttpServerRequest request, ProxyPeerAddresses peers) {
        SocketAddress client = proxyClient(request, peers);
        return client != null ? client : request.remoteAddress();
    }

    /**
     * The client Floci's TLS proxy accepted the request's connection from, or null when the proxy didn't make that
     * connection. Looked up by the connection's own socket addresses: Quarkus's proxy settings may replace the
     * request's remote address with a forwarded one, which no proxy connection has.
     */
    private static SocketAddress proxyClient(HttpServerRequest request, ProxyPeerAddresses peers) {
        HttpConnection connection = peers == null ? null : request.connection();
        if (connection == null) {
            return null;
        }
        return peers.peerOf(connection.remoteAddress(), connection.localAddress());
    }

    /** The application's registry, or null off a running application (a plain unit test). */
    private static ProxyPeerAddresses proxyPeerAddresses() {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning()) {
            return null;
        }
        // Not closed: the registry is application-scoped and shared, and closing its handle may destroy it.
        InstanceHandle<ProxyPeerAddresses> peers = container.instance(ProxyPeerAddresses.class);
        return peers.isAvailable() ? peers.get() : null;
    }
}
