package io.floci.aws.services.amplify;

import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.ProtocolException;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpRequest;
import org.apache.hc.core5.net.URIAuthority;
import org.apache.hc.core5.util.Timeout;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Sends a visitor's request to the server of a site, under the site's own host name, which frameworks compare. */
@ApplicationScoped
class AmplifyComputeProxy {

    // User Guide, "The .amplify-hosting/compute directory": "a maximum execution time of 15 minutes".
    private static final Duration RESPONSE_TIMEOUT = Duration.ofMinutes(15);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    // An open stream of events holds its connection for as long as the visitor stays.
    private static final int MAX_CONNECTIONS = 1000;
    private static final Set<String> FRAMING = Set.of("content-length", "expect", "host");

    private final CloseableHttpClient client;

    AmplifyComputeProxy() {
        client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setMaxConnTotal(MAX_CONNECTIONS)
                        .setMaxConnPerRoute(MAX_CONNECTIONS)
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(Timeout.of(CONNECT_TIMEOUT))
                                .setSocketTimeout(Timeout.of(RESPONSE_TIMEOUT)).build())
                        .build())
                .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.of(RESPONSE_TIMEOUT))
                        .setProtocolUpgradeEnabled(false).build())
                // Each request connects anew, so a server that has exited is seen before a request is sent to it.
                .setConnectionReuseStrategy((request, response, context) -> false)
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableContentCompression()
                .disableCookieManagement()
                .disableAuthCaching()
                .disableDefaultUserAgent()
                .build();
    }

    /**
     * A request for a server.
     *
     * @param host    the host the visitor asked for, with its port
     * @param uri     the path and query, as they go on the wire
     * @param headers the end-to-end headers. Those that frame the body are left out here
     * @param body    the body, or null for none
     * @param length  the length of the body, or -1 when it is not known
     */
    record Call(String method, String host, String uri, List<Map.Entry<String, String>> headers, InputStream body,
                long length) {
    }

    /** What the server answers. {@code length} is -1 when it is not known, and closing it ends the exchange. */
    record Reply(int status, List<Map.Entry<String, String>> headers, long length, InputStream body,
                 Closeable exchange) implements Closeable {

        @Override
        public void close() throws IOException {
            exchange.close();
        }
    }

    /** The server could not be reached, so it has seen nothing of the request, whose body is still unread. */
    static final class Unreachable extends IOException {
        private Unreachable(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    Reply send(EndpointInfo server, Call call) throws IOException {
        HttpHost target = new HttpHost("http", server.host(), server.port());
        BasicClassicHttpRequest request = new BasicClassicHttpRequest(call.method(), target, call.uri());
        try {
            request.setAuthority(URIAuthority.create(call.host()));
        } catch (URISyntaxException e) {
            throw new IOException("The host " + call.host() + " is malformed.", e);
        }
        for (Map.Entry<String, String> header : call.headers()) {
            if (!FRAMING.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                request.addHeader(header.getKey(), header.getValue());
            }
        }
        if (call.body() != null) {
            request.setEntity(new InputStreamEntity(call.body(), call.length(), null));
        }
        ClassicHttpResponse response;
        try {
            response = client.executeOpen(target, request, null);
        } catch (ConnectException | NoRouteToHostException | ConnectTimeoutException e) {
            throw new Unreachable(e);
        }
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        for (Header header : response.getHeaders()) {
            headers.add(Map.entry(header.getName(), header.getValue() == null ? "" : header.getValue()));
        }
        HttpEntity entity = response.getEntity();
        return new Reply(response.getCode(), headers, entity == null ? declaredLength(response)
                : entity.getContentLength(), entity == null ? null : entity.getContent(), response);
    }

    /** The length of the body that a {@code HEAD} describes. */
    private static long declaredLength(ClassicHttpResponse response) {
        try {
            Header length = response.getHeader(HttpHeaders.CONTENT_LENGTH);
            return length == null ? -1 : Long.parseLong(length.getValue().strip());
        } catch (ProtocolException | NumberFormatException e) {
            // Repeated or no number, so it says nothing.
            return -1;
        }
    }

    @PreDestroy
    void close() throws IOException {
        client.close();
    }
}
