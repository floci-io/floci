package io.floci.aws.core.common.tls;

import io.netty.handler.ssl.DelegatingSslContext;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslProvider;
import io.vertx.core.net.JdkSSLEngineOptions;
import io.vertx.core.spi.tls.DefaultSslContextFactory;
import io.vertx.core.spi.tls.SslContextFactory;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import java.util.List;
import java.util.function.Predicate;

/**
 * TLS for a listener that decides on each handshake whether to negotiate HTTP/2 with ALPN, from the server name the
 * client asked for. The choice can change while the listener runs, without the SSL context being rebuilt, which
 * drops connections as {@link ReloadingKeyManager} explains. The server needs ALPN on.
 *
 * <p>A client that offers neither HTTP/2, when it is allowed, nor HTTP/1.1 gets no ALPN answer, as from a server
 * without ALPN.
 *
 * <p>Shared code: nothing here is specific to AWS. Move it to floci-core when another emulator needs it.
 */
public final class SelectiveHttp2EngineOptions extends JdkSSLEngineOptions {

    private static final String HTTP_2 = "h2";
    private static final String HTTP_1_1 = "http/1.1";
    private static final String NO_PROTOCOL = "";

    private final Predicate<String> http2Allowed;

    /** @param http2Allowed takes the server name of a handshake, null when the client sent none */
    public SelectiveHttp2EngineOptions(Predicate<String> http2Allowed) {
        this.http2Allowed = http2Allowed;
    }

    /** A server copies its options: the copy takes the same choice. */
    @Override
    public SelectiveHttp2EngineOptions copy() {
        SelectiveHttp2EngineOptions copy = new SelectiveHttp2EngineOptions(http2Allowed);
        copy.setUseWorkerThread(getUseWorkerThread());
        return copy;
    }

    @Override
    public SslContextFactory sslContextFactory() {
        return new DefaultSslContextFactory(SslProvider.JDK, false) {
            @Override
            public SslContext create() throws SSLException {
                return new SelectiveSslContext(super.create(), http2Allowed);
            }
        };
    }

    static String select(List<String> offered, boolean http2) {
        if (http2 && offered.contains(HTTP_2)) {
            return HTTP_2;
        }
        return offered.contains(HTTP_1_1) ? HTTP_1_1 : NO_PROTOCOL;
    }

    private static final class SelectiveSslContext extends DelegatingSslContext {

        private final Predicate<String> http2Allowed;

        private SelectiveSslContext(SslContext context, Predicate<String> http2Allowed) {
            super(context);
            this.http2Allowed = http2Allowed;
        }

        @Override
        protected void initEngine(SSLEngine engine) {
            engine.setHandshakeApplicationProtocolSelector((handshaking, offered) -> select(offered,
                    http2Allowed.test(SniHostNames.requested(handshaking.getHandshakeSession()))));
        }
    }
}
