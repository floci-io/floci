package io.floci.aws.services.elbv2;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * One Application Load Balancer access log entry: the 36 fields the "Access log entries" table of the Application
 * Load Balancers guide lists, in its order, delimited by spaces. A value that is absent is {@code -}, quoted or not as
 * its field is; a time is ISO 8601 with microseconds; a processing time is in seconds with millisecond precision, or
 * {@code -1}. The fields Floci never has a value for, the desync classification, the rewrite transforms and the HTTP/2
 * stream reset codes, are always {@code -}.
 *
 * @param type                  http, https, h2, grpcs, ws or wss
 * @param time                  when the response to the client was sent, or a WebSocket connection closed
 * @param elb                   the load balancer's resource ID, such as {@code app/my-lb/50dc6c495c0c9188}
 * @param client                the client's {@code ip:port}
 * @param target                the target's {@code ip:port}, or null when no target was dispatched to or it is a
 *                              Lambda function
 * @param requestProcessing     seconds from receiving the request to sending it to a target, or -1
 * @param targetProcessing      seconds from sending it to a target to the target's response headers, or -1
 * @param responseProcessing    seconds from the target's response headers to answering the client, or -1
 * @param elbStatus             the status the load balancer answered the client with
 * @param targetStatus          the status the target answered with, or null when none answered
 * @param receivedBytes         the request's size, headers included
 * @param sentBytes             the response's size, headers included
 * @param requestLine           the method, {@code protocol://host:port/uri} and HTTP version
 * @param userAgent             the client's User-Agent, or null
 * @param sslCipher             the negotiated cipher's OpenSSL name, or null on an HTTP listener
 * @param sslProtocol           the negotiated protocol, or null on an HTTP listener
 * @param targetGroupArn        the target group's ARN, or null when no target group was involved
 * @param traceId               the X-Amzn-Trace-Id header's contents
 * @param domainName            the SNI server name the client sent, or null
 * @param chosenCertArn         the ARN of the certificate presented to the client, or null
 * @param matchedRulePriority   the matched rule's priority, {@code 0} for the default rule, or null
 * @param requestCreationTime   when the request was received
 * @param actionsExecuted       the actions taken, comma-separated, or null
 * @param redirectUrl           the redirect's Location, or null
 * @param errorReason           the reason code of a failed Lambda invocation, or null
 * @param connTraceId           the client connection's ID, {@code TID_} and hex digits
 * @param ipAddress             the address of the load balancer node that handled the request
 */
record ElbV2AccessLogRecord(String type, Instant time, String elb, String client, String target,
                            double requestProcessing, double targetProcessing, double responseProcessing,
                            int elbStatus, Integer targetStatus, long receivedBytes, long sentBytes,
                            String requestLine, String userAgent, String sslCipher, String sslProtocol,
                            String targetGroupArn, String traceId, String domainName, String chosenCertArn,
                            String matchedRulePriority, Instant requestCreationTime, String actionsExecuted,
                            String redirectUrl, String errorReason, String connTraceId, String ipAddress) {

    /** A processing time for a step that never happened. */
    static final double NOT_MEASURED = -1;

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);
    private static final String ABSENT = "-";

    /** The entry as the line it is written as, without the line break. */
    String line() {
        String targetStatusText = targetStatus == null ? null : String.valueOf(targetStatus);
        return String.join(" ",
                field(type),
                TIME.format(time),
                field(elb),
                field(client),
                field(target),
                seconds(requestProcessing),
                seconds(targetProcessing),
                seconds(responseProcessing),
                String.valueOf(elbStatus),
                field(targetStatusText),
                String.valueOf(receivedBytes),
                String.valueOf(sentBytes),
                quoted(requestLine),
                quoted(userAgent),
                field(sslCipher),
                field(sslProtocol),
                field(targetGroupArn),
                quoted(traceId),
                quoted(domainName),
                quoted(chosenCertArn),
                field(matchedRulePriority),
                TIME.format(requestCreationTime),
                quoted(actionsExecuted),
                quoted(redirectUrl),
                quoted(errorReason),
                quoted(target),
                quoted(targetStatusText),
                quoted(null),
                quoted(null),
                field(connTraceId),
                quoted(null),
                quoted(null),
                quoted(null),
                field(ipAddress),
                field(null),
                field(null));
    }

    private static String seconds(double value) {
        return value < 0 ? "-1" : String.format(Locale.ROOT, "%.3f", value);
    }

    private static String field(String value) {
        return value == null || value.isEmpty() || value.chars().anyMatch(Character::isWhitespace) ? ABSENT : value;
    }

    private static String quoted(String value) {
        if (value == null || value.isEmpty()) {
            return "\"" + ABSENT + "\"";
        }
        StringBuilder escaped = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"', '\\' -> escaped.append('\\').append(c);
                case '\r', '\n' -> escaped.append(' ');
                default -> escaped.append(c);
            }
        }
        return escaped.append('"').toString();
    }
}
