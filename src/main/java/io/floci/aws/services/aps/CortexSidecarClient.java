package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.floci.aws.core.common.auth.SigV4aSignature;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Forwards a workspace's Prometheus-compatible API request to Cortex, as the workspace's tenant.
 *
 * <p>Each AMP route maps onto the Cortex endpoint that serves the same Prometheus API: remote
 * write is the distributor's {@code /api/v1/push}, the other {@code api/v1} routes sit under
 * Cortex's Prometheus prefix {@code /prometheus}, and the Alertmanager v2 routes under its
 * Alertmanager prefix {@code /alertmanager}.
 *
 * <p>Only the headers a Prometheus API reads are forwarded: the request's content type, length and
 * encoding, what it accepts, and the remote write protocol version; and those Cortex logs a query with,
 * which query logging reports: the caller's user agent, and the dashboard and panel Grafana names in
 * {@value #DASHBOARD_UID_HEADER} and {@value #PANEL_ID_HEADER}. The caller's credentials and any
 * {@code X-Scope-OrgID} it sent stay behind, since the tenant is always the workspace's. The
 * response comes back with its status, its content type and encoding, and its body, streamed.
 */
@ApplicationScoped
public class CortexSidecarClient {

    static final String TENANT_HEADER = "X-Scope-OrgID";
    static final String DASHBOARD_UID_HEADER = "X-Dashboard-Uid";
    static final String PANEL_ID_HEADER = "X-Panel-Id";
    static final List<String> FORWARDED_REQUEST_HEADERS = List.of("Content-Type", "Content-Encoding", "Accept",
            "X-Prometheus-Remote-Write-Version", "User-Agent", DASHBOARD_UID_HEADER, PANEL_ID_HEADER);
    static final List<String> FORWARDED_RESPONSE_HEADERS = List.of("Content-Type", "Content-Encoding");
    /** The query parameters a presigned request carries its signature in: Floci's to read, never Cortex's. */
    static final Set<String> SIGNING_PARAMETERS = Stream.concat(SigV4SignedRequest.PRESIGN_PARAMETERS.stream(),
            Stream.of(SigV4aSignature.REGION_SET)).collect(Collectors.toUnmodifiableSet());

    private static final Logger LOG = Logger.getLogger(CortexSidecarClient.class);
    private static final String REMOTE_WRITE = "api/v1/remote_write";
    private static final String PROMETHEUS_API = "api/v1/";
    private static final String ALERTMANAGER = "alertmanager/";

    /** What Cortex answered: the status, the headers passed on, and the body. */
    record Reply(int status, Map<String, List<String>> headers, InputStream body) {
    }

    private final HttpClient httpClient;

    public CortexSidecarClient() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    CortexSidecarClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    /**
     * The Cortex path that serves a workspace route, from the route's path below
     * {@code /workspaces/<id>/}.
     *
     * @throws IllegalArgumentException for a route no Cortex endpoint serves
     */
    static String cortexPath(String route) {
        if (route.equals(REMOTE_WRITE)) {
            return "/api/v1/push";
        }
        if (route.startsWith(PROMETHEUS_API)) {
            return "/prometheus/" + route;
        }
        if (route.startsWith(ALERTMANAGER)) {
            return CortexSidecarManager.ALERTMANAGER_PREFIX + "/" + route.substring(ALERTMANAGER.length());
        }
        throw new IllegalArgumentException("No Cortex endpoint serves the workspace route " + route);
    }

    /**
     * The raw query without a presigned request's signing parameters, every other parameter left as it was
     * encoded; null when nothing is left.
     */
    static String withoutSigningParameters(String rawQuery) {
        if (rawQuery == null) {
            return null;
        }
        String kept = Stream.of(rawQuery.split("&", -1))
                .filter(parameter -> !SIGNING_PARAMETERS.contains(name(parameter)))
                .collect(Collectors.joining("&"));
        return kept.isEmpty() ? null : kept;
    }

    private static String name(String parameter) {
        int equals = parameter.indexOf('=');
        String raw = equals < 0 ? parameter : parameter.substring(0, equals);
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            // Not percent-encoding, so not one of the signing parameters' names either.
            return raw;
        }
    }

    /**
     * Sends the request to Cortex for the tenant and returns what it answered.
     *
     * @param cortex   the base URL of the Cortex to send it to, which may have to start it first
     * @param route    the request's raw path below {@code /workspaces/<id>/}
     * @param rawQuery the request's raw query string, or null for none
     * @param header   the request's header values by name
     * @param body     the request's body, or null for none
     */
    Reply forward(Supplier<String> cortex, String tenant, String method, String route, String rawQuery,
                  Function<String, List<String>> header, InputStream body) {
        String query = withoutSigningParameters(rawQuery);
        String path = cortexPath(route) + (query == null ? "" : "?" + query);
        URI target;
        try {
            // Built here so a configured Cortex URL that is no URI is answered as one Cortex cannot be reached at.
            target = URI.create(cortex.get() + path);
        } catch (AwsException e) {
            // Already the answer AWS gives, such as the capacity error of a service's container budget.
            throw e;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Cortex could not be reached for the AMP route {0}", route);
            throw new AwsException("InternalServerException", "Cortex could not be reached: " + e.getMessage(), 500);
        }
        // Cortex's HTTP server has its read timeout to take the request and its write timeout to answer it,
        // so a Cortex that has answered neither by then never will.
        HttpRequest.Builder request = HttpRequest.newBuilder(target)
                .timeout(CortexSidecarManager.HTTP_READ_TIMEOUT.plus(CortexSidecarManager.HTTP_WRITE_TIMEOUT))
                .header(TENANT_HEADER, tenant);
        for (String name : FORWARDED_REQUEST_HEADERS) {
            for (String value : header.apply(name)) {
                request.header(name, value);
            }
        }
        request.method(method, publisher(body, header.apply("Content-Length"), header.apply("Transfer-Encoding")));
        try {
            HttpResponse<InputStream> response = httpClient.send(request.build(), BodyHandlers.ofInputStream());
            Map<String, List<String>> headers = new LinkedHashMap<>();
            for (String name : FORWARDED_RESPONSE_HEADERS) {
                List<String> values = response.headers().allValues(name);
                if (!values.isEmpty()) {
                    headers.put(name, values);
                }
            }
            return new Reply(response.statusCode(), headers, response.body());
        } catch (IOException e) {
            LOG.warnv(e, "Cortex failed the AMP route {0}", route);
            throw new AwsException("InternalServerException", "Cortex did not answer: " + e.getMessage(), 500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("InternalServerException", "Interrupted while waiting for Cortex", 500);
        }
    }

    /**
     * The body as sent: of the length the caller gave, and otherwise streamed for as long as it lasts,
     * since a chunked HTTP/1.1 request, like an HTTP/2 one, may carry a body that no header sizes.
     */
    private static BodyPublisher publisher(InputStream body, List<String> contentLength,
                                           List<String> transferEncoding) {
        if (body == null) {
            return BodyPublishers.noBody();
        }
        if (contentLength.size() == 1) {
            // The HTTP server already refused a request whose Content-Length is not a number.
            long length = Long.parseLong(contentLength.get(0).strip());
            return length == 0 ? BodyPublishers.noBody()
                    : BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(() -> body), length);
        }
        boolean chunked = transferEncoding.stream().anyMatch(value -> value.toLowerCase(Locale.ROOT).contains("chunked"));
        if (chunked) {
            return BodyPublishers.ofInputStream(() -> body);
        }
        // No header says whether there is a body, so its first byte does: a GET's stream ends at once.
        PushbackInputStream stream = new PushbackInputStream(body);
        try {
            int first = stream.read();
            if (first < 0) {
                return BodyPublishers.noBody();
            }
            stream.unread(first);
        } catch (IOException e) {
            throw new AwsException("InternalServerException", "The request body could not be read: " + e.getMessage(),
                    500);
        }
        return BodyPublishers.ofInputStream(() -> stream);
    }
}
