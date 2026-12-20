package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.tls.SniHostNames;
import io.floci.aws.core.common.tls.TlsCipherSuiteNames;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.SocketAddress;

import javax.net.ssl.SSLSession;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.time.Instant;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What an Application Load Balancer did with one request, gathered as the data plane handles it and turned into its
 * {@link ElbV2AccessLogRecord} once the response is sent, or for a WebSocket once the connection closes. The steps
 * the guide times are marked as they happen: the request sent to a target, the target's response headers received,
 * and the response to the client started. A step that never happened leaves its time {@code -1}. Every mark is made
 * on the request's event loop.
 */
final class ElbV2AccessLogEntry {

    private static final int MAX_USER_AGENT_LENGTH = 8 * 1024;
    private static final long NOT_YET = -1;
    private static final int LINE_BREAK = 2;

    private final HttpServerRequest request;
    private final String client;
    private final String loadBalancerId;
    private final String nodeAddress;
    private final int listenerPort;
    private final Function<Certificate, String> certificateArns;
    private final String connTraceId;
    private final Consumer<ElbV2AccessLogRecord> sink;
    private final Instant requestCreationTime;
    private final long startNanos;
    private final long requestHeaderBytes;

    private String matchedRulePriority;
    private String action;
    private String targetGroupArn;
    private String target;
    private boolean grpc;
    private boolean webSocket;
    private long dispatchedNanos = NOT_YET;
    private long targetRespondedNanos = NOT_YET;
    private long responseStartedNanos = NOT_YET;
    private Integer targetStatus;
    private String errorReason;
    private long tunnelReceivedBytes;
    private long tunnelSentBytes;
    private boolean finished;

    /**
     * @param request         the request, before the load balancer changed any of its headers
     * @param client          the client it came from
     * @param loadBalancerArn the load balancer that received it
     * @param nodeAddress     the address of the node that handled it
     * @param listenerPort    the listener's port
     * @param certificateArns the ARN of the listener certificate whose leaf a handshake presented, or null for none
     * @param connTraceId     the client connection's ID
     * @param sink            takes the record, or null when the load balancer keeps no access logs
     */
    ElbV2AccessLogEntry(HttpServerRequest request, SocketAddress client, String loadBalancerArn, String nodeAddress,
                        int listenerPort, Function<Certificate, String> certificateArns, String connTraceId,
                        Consumer<ElbV2AccessLogRecord> sink) {
        this.request = request;
        this.client = client == null ? null : client.hostAddress() + ":" + client.port();
        this.loadBalancerId = ElbV2AccessLogs.loadBalancerId(loadBalancerArn);
        this.nodeAddress = nodeAddress;
        this.listenerPort = listenerPort;
        this.certificateArns = certificateArns;
        this.connTraceId = connTraceId;
        this.sink = sink;
        this.requestCreationTime = Instant.now();
        this.startNanos = System.nanoTime();
        // Counted before the load balancer adds its own headers, such as X-Amzn-Trace-Id.
        this.requestHeaderBytes = sink == null ? 0
                : requestLineBytes(request) + headerBytes(request.headers()) + LINE_BREAK;
    }

    /** The rule that matched: {@code 0} for the default rule, else its priority. */
    void matched(boolean defaultRule, String priority) {
        matchedRulePriority = defaultRule ? "0" : priority;
    }

    /** The routing action taken, such as {@code forward}. */
    void action(String type) {
        action = type;
    }

    /** The target group the request was forwarded to, and whether it serves gRPC. */
    void targetGroup(String arn, boolean grpcTargets) {
        targetGroupArn = arn;
        grpc = grpcTargets;
    }

    /** The instance or IP target picked for the request. */
    void target(String host, int port) {
        target = host + ":" + port;
    }

    /** The request is being sent to the target, which a WebSocket handshake turns into a connection. */
    void dispatched(boolean upgrade) {
        dispatchedNanos = System.nanoTime();
        webSocket = upgrade;
    }

    /** The target answered with {@code status}. */
    void targetResponded(int status) {
        targetRespondedNanos = System.nanoTime();
        targetStatus = status;
    }

    /** The load balancer starts sending the client the target's response: only a relayed response is timed. */
    void responseStarted() {
        if (targetStatus != null && responseStartedNanos == NOT_YET) {
            responseStartedNanos = System.nanoTime();
        }
    }

    /** The target answered without a response the load balancer could relay, which ends its part. */
    void targetFailed(String reason) {
        if (targetRespondedNanos == NOT_YET) {
            targetRespondedNanos = System.nanoTime();
        }
        targetStatus = null;
        responseStartedNanos = NOT_YET;
        errorReason = reason;
    }

    /** {@code bytes} more crossed an upgraded connection, from the client when {@code fromClient}. */
    void tunnelled(boolean fromClient, int bytes) {
        if (fromClient) {
            tunnelReceivedBytes += bytes;
        } else {
            tunnelSentBytes += bytes;
        }
    }

    /** Whether the request became a WebSocket connection, whose entry is made once it closes. */
    boolean webSocket() {
        return webSocket && targetStatus != null && targetStatus == 101;
    }

    /** Whether the load balancer keeps access logs, so the entry will be recorded. */
    boolean recording() {
        return sink != null;
    }

    /** Records the entry, once, when the load balancer keeps access logs. */
    void finish() {
        if (sink != null && !finished) {
            finished = true;
            sink.accept(record());
        }
    }

    /** The entry, made as the response to the client has been sent or, for a WebSocket, the connection closed. */
    ElbV2AccessLogRecord record() {
        HttpServerResponse response = request.response();
        boolean secure = request.isSSL();
        SSLSession session = secure ? request.sslSession() : null;
        String location = "redirect".equals(action) ? response.headers().get("Location") : null;
        return new ElbV2AccessLogRecord(type(secure), Instant.now(), loadBalancerId, client, target,
                seconds(startNanos, dispatchedNanos), seconds(dispatchedNanos, targetRespondedNanos),
                seconds(targetRespondedNanos, responseStartedNanos), response.getStatusCode(), targetStatus,
                requestHeaderBytes + request.bytesRead() + tunnelReceivedBytes,
                responseHeaderBytes(response) + response.bytesWritten() + tunnelSentBytes, requestLine(secure),
                userAgent(), session == null ? null : TlsCipherSuiteNames.openSsl(session.getCipherSuite()),
                session == null ? null : session.getProtocol(), targetGroupArn,
                request.getHeader(ElbV2TraceHeader.NAME), SniHostNames.requested(session),
                session == null ? null : chosenCertificateArn(session), matchedRulePriority, requestCreationTime,
                action, location, errorReason, connTraceId, nodeAddress);
    }

    private String type(boolean secure) {
        if (webSocket()) {
            return secure ? "wss" : "ws";
        }
        if (!secure) {
            return "http";
        }
        if (grpc) {
            return "grpcs";
        }
        return request.version() == HttpVersion.HTTP_2 ? "h2" : "https";
    }

    // The method, protocol://host:port/uri and HTTP version, with the URI as the client sent it.
    private String requestLine(boolean secure) {
        String host = RequestHost.of(request);
        if (host == null || host.isEmpty()) {
            host = request.localAddress().hostAddress();
        }
        int colon = host.lastIndexOf(':');
        if (colon > host.lastIndexOf(']')) {
            host = host.substring(0, colon);
        }
        String uri = request.uri().startsWith("/") ? request.uri() : request.path()
                + (request.query() == null ? "" : "?" + request.query());
        return request.method().name() + " " + (secure ? "https" : "http") + "://" + host + ":" + listenerPort + uri
                + " " + version(request.version());
    }

    private String userAgent() {
        String userAgent = request.getHeader("User-Agent");
        return userAgent == null || userAgent.length() <= MAX_USER_AGENT_LENGTH
                ? userAgent : userAgent.substring(0, MAX_USER_AGENT_LENGTH);
    }

    // The listener certificate the client was presented, found by the leaf the handshake sent.
    private String chosenCertificateArn(SSLSession session) {
        Certificate[] presented = session.getLocalCertificates();
        return presented == null || presented.length == 0 ? null : certificateArns.apply(presented[0]);
    }

    private static double seconds(long fromNanos, long toNanos) {
        return fromNanos == NOT_YET || toNanos == NOT_YET
                ? ElbV2AccessLogRecord.NOT_MEASURED : (toNanos - fromNanos) / 1_000_000_000.0;
    }

    private static long requestLineBytes(HttpServerRequest request) {
        return utf8Length(request.method().name() + " " + request.uri() + " " + version(request.version()))
                + LINE_BREAK;
    }

    private static long responseHeaderBytes(HttpServerResponse response) {
        long statusLine = utf8Length("HTTP/1.1 " + response.getStatusCode() + " " + response.getStatusMessage())
                + LINE_BREAK;
        return statusLine + headerBytes(response.headers()) + LINE_BREAK;
    }

    private static long headerBytes(MultiMap headers) {
        long bytes = 0;
        for (Map.Entry<String, String> header : headers) {
            bytes += utf8Length(header.getKey()) + 2 + utf8Length(header.getValue()) + LINE_BREAK;
        }
        return bytes;
    }

    private static long utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String version(HttpVersion version) {
        return switch (version) {
            case HTTP_1_0 -> "HTTP/1.0";
            case HTTP_2 -> "HTTP/2.0";
            default -> "HTTP/1.1";
        };
    }
}
