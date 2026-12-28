package io.floci.aws.core.common;

import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** The size of a message's head as HTTP/1.1 writes it, and the name of its protocol, for access logs. */
public final class HttpMessageSize {

    private static final int LINE_BREAK = 2;

    private HttpMessageSize() {
    }

    /** The bytes of the request line, the headers and the empty line after them. */
    public static long headOf(HttpServerRequest request) {
        return headOf(request.method().name() + " " + request.uri() + " " + protocol(request.version()),
                request.headers());
    }

    /** The bytes of the status line, the headers and the empty line after them. */
    public static long headOf(HttpServerResponse response) {
        return headOf("HTTP/1.1 " + response.getStatusCode() + " " + response.getStatusMessage(), response.headers());
    }

    /** The bytes of {@code startLine}, {@code headers} and the empty line after them. */
    private static long headOf(String startLine, MultiMap headers) {
        long bytes = utf8Length(startLine) + LINE_BREAK;
        for (Map.Entry<String, String> header : headers) {
            bytes += utf8Length(header.getKey()) + 2 + utf8Length(header.getValue()) + LINE_BREAK;
        }
        return bytes + LINE_BREAK;
    }

    /** The protocol as an access log names it, such as {@code HTTP/1.1}. */
    public static String protocol(HttpVersion version) {
        return switch (version) {
            case HTTP_1_0 -> "HTTP/1.0";
            case HTTP_2 -> "HTTP/2.0";
            default -> "HTTP/1.1";
        };
    }

    private static long utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
