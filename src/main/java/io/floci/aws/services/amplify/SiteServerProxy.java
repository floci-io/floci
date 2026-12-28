package io.floci.aws.services.amplify;

import io.floci.aws.core.common.HttpRelay;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.amplify.SiteServers.Server;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.ProtocolException;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpRequest;
import org.apache.hc.core5.net.URIAuthority;
import org.apache.hc.core5.util.Timeout;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * Sends a visitor's request to the server of a site, under the site's own host name, which frameworks compare, and
 * passes the answer on.
 */
@ApplicationScoped
public class SiteServerProxy {

    private static final String FORWARDED_FOR = "X-Forwarded-For";
    private static final int BUFFER_BYTES = 16 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    // An open stream of events holds its connection for as long as the visitor stays.
    private static final int MAX_CONNECTIONS = 1000;
    private static final Set<String> FRAMING = Set.of("content-length", "expect", "host");

    private final CloseableHttpClient client;

    public SiteServerProxy() {
        client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setMaxConnTotal(MAX_CONNECTIONS)
                        .setMaxConnPerRoute(MAX_CONNECTIONS)
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(Timeout.of(CONNECT_TIMEOUT)).build())
                        .build())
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
     * @param timeout how long the server may send nothing
     */
    public record Call(String method, String host, String uri, List<Map.Entry<String, String>> headers,
                       InputStream body, long length, Duration timeout) {

        /**
         * The call that passes a visitor's request on.
         *
         * @param body the visitor's, or null to pass none on
         */
        public static Call of(HttpServerRequest request, String uri, InputStream body, Duration timeout)
                throws IOException {
            String host = RequestHost.of(request);
            MultiMap sent = HttpRelay.endToEnd(request.headers());
            String visitor = request.remoteAddress().hostAddress();
            String before = sent.get(FORWARDED_FOR);
            sent.set(FORWARDED_FOR, before == null ? visitor : before + ", " + visitor);
            sent.set("X-Forwarded-Proto", request.scheme());
            sent.set("X-Forwarded-Host", host);
            String declared = request.getHeader(HttpHeaders.CONTENT_LENGTH);
            boolean chunked = request.getHeader("Transfer-Encoding") != null;
            InputStream passed = body;
            if (declared == null && !chunked && request.version() != HttpVersion.HTTP_2) {
                passed = null;
            } else if (body != null && declared == null && !chunked) {
                // Over HTTP/2 only reading tells whether there is a body.
                PushbackInputStream unread = new PushbackInputStream(body);
                int first = unread.read();
                if (first >= 0) {
                    unread.unread(first);
                }
                passed = first >= 0 ? unread : null;
            }
            return new Call(request.method().name(), host, uri, sent.entries(), passed,
                    declared == null || chunked ? -1 : Long.parseLong(declared.strip()), timeout);
        }
    }

    /** What the server answers. {@code length} is -1 when it is not known, and closing it ends the exchange. */
    public record Reply(int status, List<Map.Entry<String, String>> headers, long length, InputStream body,
                        Closeable exchange) implements Closeable {

        /** The answer to the visitor, with an entity that is a {@link Relay} if it has a body. */
        public Response.ResponseBuilder toResponse() throws IOException {
            Response.ResponseBuilder response = Response.status(status);
            MultiMap answered = MultiMap.caseInsensitiveMultiMap();
            headers.forEach(header -> answered.add(header.getKey(), header.getValue()));
            HttpRelay.endToEnd(answered).remove(HttpHeaders.CONTENT_LENGTH)
                    .forEach(header -> response.header(header.getKey(), header.getValue()));
            if (length >= 0) {
                response.header(HttpHeaders.CONTENT_LENGTH, length);
            }
            if (body == null) {
                close();
            } else {
                response.entity(new Relay(this));
            }
            return response;
        }

        @Override
        public void close() throws IOException {
            exchange.close();
        }
    }

    /** The server could not be reached, so it has seen nothing of the request, whose body is still unread. */
    public static final class Unreachable extends IOException {
        private Unreachable(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** The body of a server's answer. Each part goes to the visitor as it comes, as a framework streams a page. */
    static final class Relay implements StreamingOutput {
        private final Reply reply;
        private LongConsumer done = bytes -> { };

        private Relay(Reply reply) {
            this.reply = reply;
        }

        void whenDone(LongConsumer action) {
            done = action;
        }

        @Override
        public void write(OutputStream out) throws IOException {
            long bytes = 0;
            try (reply) {
                byte[] buffer = new byte[BUFFER_BYTES];
                for (int read = reply.body().read(buffer); read >= 0; read = reply.body().read(buffer)) {
                    out.write(buffer, 0, read);
                    out.flush();
                    bytes += read;
                }
            } finally {
                done.accept(bytes);
            }
        }
    }

    /** Finds the server for a request, and starts it if need be. */
    @FunctionalInterface
    public interface Finder {
        Server find() throws IOException;
    }

    /**
     * Asks the server, once more when it turns out to have exited before it got the request.
     *
     * @param hasExited told of a server that failed the request, see {@link SiteServers#hasExited}
     */
    public Reply ask(Finder finder, Predicate<Server> hasExited, Call call) throws IOException {
        Server server = finder.find();
        try {
            return send(server.endpoint(), call);
        } catch (Unreachable e) {
            if (!hasExited.test(server)) {
                throw e;
            }
            return send(finder.find().endpoint(), call);
        } catch (IOException e) {
            hasExited.test(server);
            throw e;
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
        HttpClientContext context = HttpClientContext.create();
        context.setRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.of(call.timeout()))
                .setProtocolUpgradeEnabled(false).build());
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
            response = client.executeOpen(target, request, context);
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
