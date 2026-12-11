package io.floci.aws.core.common;

import io.floci.aws.config.ProxyPeerAddresses;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InstanceHandle;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;

/**
 * The address a request was made from, as CloudTrail's {@code sourceIPAddress} names it: the remote address of the
 * connection the request arrived on. With TLS on, a request reaches Quarkus through Floci's own TLS proxy, whose
 * connection comes from loopback; the address is then that of the client the proxy accepted, as
 * {@link ProxyPeerAddresses} records it. An {@code X-Forwarded-For} header is not read on its own, since any client
 * can send one. Behind a proxy that Quarkus's own proxy settings trust, Quarkus gives the request the address that
 * proxy forwards as its remote address.
 */
public final class RequestSourceAddress {

    private RequestSourceAddress() {
    }

    /** The request's remote host, or null when the connection names none. */
    public static String of(HttpServerRequest request) {
        return of(request, proxyPeerAddresses());
    }

    /** As above, with {@code peers} the registry of the clients Floci's TLS proxy carries, or null for none. */
    public static String of(HttpServerRequest request, ProxyPeerAddresses peers) {
        SocketAddress remote = request.remoteAddress();
        if (remote == null) {
            return null;
        }
        SocketAddress client = peers == null ? remote : peers.resolve(remote, request.localAddress());
        return client != null ? client.host() : remote.host();
    }

    /** The application's registry, or null off a running application (a plain unit test). */
    private static ProxyPeerAddresses proxyPeerAddresses() {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning()) {
            return null;
        }
        try (InstanceHandle<ProxyPeerAddresses> peers = container.instance(ProxyPeerAddresses.class)) {
            return peers.isAvailable() ? peers.get() : null;
        }
    }
}
