package io.floci.aws.core.common;

import java.time.Duration;
import java.util.Map;

/**
 * Where a request to an application UI's host goes ({@link AppUiProxy}): the interface's address; each link to one of
 * its sibling interfaces its pages hold, as their daemons write it, and as the browser reaches that interface; what
 * to do when the address does not answer, and how such a request is answered, {@code unansweredStatus} with a page
 * saying {@code unanswered}, or, where that is null, a {@code 502} saying why; else why the request is refused, with
 * its HTTP status; the {@code headers} the request goes on with besides its own, in place of any it has of those
 * names; how long the interface may send nothing before the request is given up, {@code idleTimeout}, or null for
 * the proxy's own; and whether the interface serves HTTPS, {@code tls}, with a certificate of its own making that
 * nothing could check, as one in a container Floci started does, or its cluster's own, which need not name the address
 * Floci reaches it at, in place of HTTP.
 */
public record AppUiRoute(String host, int port, Map<String, String> rewrites, Runnable unreachable, int status,
                         String refusal, int unansweredStatus, String unanswered, Map<String, String> headers,
                         Duration idleTimeout, boolean tls) {

    /** A route that adds no header of its own, whose interface is given up as the proxy's are, and serves HTTP. */
    public AppUiRoute(String host, int port, Map<String, String> rewrites, Runnable unreachable, int status,
                      String refusal, int unansweredStatus, String unanswered) {
        this(host, port, rewrites, unreachable, status, refusal, unansweredStatus, unanswered, Map.of(), null, false);
    }

    /** A route whose interface, when it does not answer, is a {@code 502}. */
    public AppUiRoute(String host, int port, Map<String, String> rewrites, Runnable unreachable, int status,
                      String refusal) {
        this(host, port, rewrites, unreachable, status, refusal, 502, null);
    }

    /** A request refused with {@code status}, its page saying {@code refusal}. */
    public static AppUiRoute refused(int status, String refusal) {
        return new AppUiRoute(null, 0, Map.of(), () -> { }, status, refusal);
    }

    /**
     * A request to the interface at {@code host} and {@code port}, whose pages link to no sibling, answered with
     * {@code unansweredStatus} and a page saying {@code unanswered} while the interface does not answer.
     */
    public static AppUiRoute to(String host, int port, int unansweredStatus, String unanswered) {
        return new AppUiRoute(host, port, Map.of(), () -> { }, 0, null, unansweredStatus, unanswered);
    }

    /** This route, its requests going on with {@code headers} too. */
    public AppUiRoute withHeaders(Map<String, String> headers) {
        return new AppUiRoute(host, port, rewrites, unreachable, status, refusal, unansweredStatus, unanswered,
                Map.copyOf(headers), idleTimeout, tls);
    }

    /** This route, its interface given up once it has sent nothing for {@code idleTimeout}, null for the proxy's. */
    public AppUiRoute withIdleTimeout(Duration idleTimeout) {
        return new AppUiRoute(host, port, rewrites, unreachable, status, refusal, unansweredStatus, unanswered,
                headers, idleTimeout, tls);
    }

    /**
     * This route, its interface serving HTTPS with a certificate of its own making, or its cluster's own, which the
     * proxy takes as it is.
     */
    public AppUiRoute withTls() {
        return new AppUiRoute(host, port, rewrites, unreachable, status, refusal, unansweredStatus, unanswered,
                headers, idleTimeout, true);
    }
}
