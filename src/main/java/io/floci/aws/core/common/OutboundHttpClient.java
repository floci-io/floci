package io.floci.aws.core.common;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.util.Timeout;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.UnknownHostException;

/** Clients for configured endpoints that may be local but must never reach instance metadata. */
public final class OutboundHttpClient {

    private OutboundHttpClient() {
    }

    public static DnsResolver checkedResolver(DnsResolver delegate) {
        return new ValidatingDnsResolver(delegate, (host, addresses) -> {
            try {
                SsrfProtection.rejectMetadataAddresses(addresses, host);
            } catch (IOException e) {
                UnknownHostException failure = new UnknownHostException("Endpoint resolves to a metadata address");
                failure.initCause(e);
                throw failure;
            }
        });
    }

    public static HttpClientBuilder builder(PoolingHttpClientConnectionManagerBuilder pool, DnsResolver resolver,
                                            SSLContext sslContext, Timeout socketTimeout) {
        pool.setDnsResolver(checkedResolver(resolver))
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(5)).setSocketTimeout(socketTimeout).build());
        if (sslContext != null) {
            pool.setTlsSocketStrategy(ClientTlsStrategyBuilder.create().setSslContext(sslContext).buildClassic());
        }
        return HttpClients.custom().setConnectionManager(pool.build())
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                .disableAuthCaching().disableContentCompression();
    }
}
