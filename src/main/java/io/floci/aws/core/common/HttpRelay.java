package io.floci.aws.core.common;

import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Relays an HTTP request to a backend and the backend's answer back, leaving out the hop-by-hop headers, which belong
 * to one connection: the ones HTTP/1.1 names, and each one a message's {@code Connection} header names. It asks the
 * backend for itself as the host. Lifted out of {@code MwaaWebProxy} (an MWAA
 * environment's webserver), which carried it as its own, for any HTTP front Floci serves before a container.
 */
public final class HttpRelay {

    /** The headers of a single connection, as HTTP/1.1 names them, which a relay leaves out each way. */
    private static final Set<String> HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade");

    private HttpRelay() {
    }

    /** {@code headers} without the hop-by-hop ones, as a new map a caller may change before it forwards them. */
    public static MultiMap endToEnd(MultiMap headers) {
        Set<String> hopByHop = hopByHop(headers);
        MultiMap kept = MultiMap.caseInsensitiveMultiMap();
        headers.forEach(header -> {
            if (!hopByHop.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                kept.add(header.getKey(), header.getValue());
            }
        });
        return kept;
    }

    /**
     * Sends {@code request}'s method and URI, with {@code headers} and {@code body}, to {@code host}:{@code port}, and
     * answers it with the backend's status, end-to-end headers and body: 503 when the backend can't be asked, 502
     * when its answer doesn't come. A header sent more than once, {@code Set-Cookie} say, keeps every value.
     */
    public static void forward(HttpClient client, HttpServerRequest request, Buffer body, String host, int port,
                               MultiMap headers) {
        forward(client, request, request.uri(), body, host, port, headers);
    }

    /** As {@link #forward(HttpClient, HttpServerRequest, Buffer, String, int, MultiMap)}, to {@code uri}. */
    public static void forward(HttpClient client, HttpServerRequest request, String uri, Buffer body, String host,
                               int port, MultiMap headers) {
        RequestOptions options = new RequestOptions()
                .setHost(host)
                .setPort(port)
                .setURI(uri)
                .setMethod(request.method());
        client.request(options)
                .onSuccess(backendRequest -> {
                    backendRequest.headers().addAll(headers);
                    backendRequest.putHeader("Host", host + ":" + port);
                    backendRequest.send(body)
                            .onSuccess(answer -> {
                                request.response().setStatusCode(answer.statusCode());
                                request.response().headers().addAll(endToEnd(answer.headers()));
                                answer.body()
                                        .onSuccess(request.response()::end)
                                        .onFailure(e -> request.response().setStatusCode(502).end("Body error"));
                            })
                            .onFailure(e -> request.response().setStatusCode(502).end("Bad gateway"));
                })
                .onFailure(e -> request.response().setStatusCode(503).end("Service unavailable"));
    }

    /** Whether {@code name} is one of HTTP/1.1's fixed hop-by-hop headers. */
    public static boolean isHopByHop(String name) {
        return name != null && HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT));
    }

    /** The names of {@code headers}' hop-by-hop headers, lower case: HTTP/1.1's, and those its Connection names. */
    public static Set<String> hopByHop(Map<String, List<String>> headers) {
        Set<String> names = new HashSet<>(HOP_BY_HOP);
        if (headers == null) {
            return names;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if ("connection".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                addConnectionTokens(names, entry.getValue());
            }
        }
        return names;
    }

    /** The names of {@code headers}' hop-by-hop headers, lower case: HTTP/1.1's, and those its Connection names. */
    private static Set<String> hopByHop(MultiMap headers) {
        Set<String> names = new HashSet<>(HOP_BY_HOP);
        addConnectionTokens(names, headers.getAll("Connection"));
        return names;
    }

    private static void addConnectionTokens(Set<String> names, Iterable<String> values) {
        for (String value : values) {
            if (value == null) {
                continue;
            }
            for (String option : value.split(",")) {
                String name = option.trim().toLowerCase(Locale.ROOT);
                if (!name.isEmpty()) {
                    names.add(name);
                }
            }
        }
    }
}
